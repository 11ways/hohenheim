package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.instance.StopKind;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * An instance template (the Pterodactyl "egg" analogue): an operator-curated preset of
 * kind + settings, a TYPED variable schema (instance_template_variables), config files
 * (instance_template_files), an optional install step and a declared reinstall data
 * policy. Templates are the DEFAULT source of instance images -- a tenant creates from
 * an APPROVED template; an arbitrary image needs the {@code image_any} capability
 * (InstanceImagePolicy).
 *
 * AIDEV-NOTE: there is deliberately NO separate port_requirements structure. The kind
 * settings' own {@code container_port} + {@code port_protocol} + {@code port_exposure}
 * + {@code host_port} ARE the port requirement (they grew WITH the pre-allocation
 * enforcement, as this note always demanded). A multi-port LIST still does not exist
 * because the runtime honors exactly one publication per instance; grow the list only
 * together with the runtime that enforces it.
 *
 * AIDEV-NOTE: {@code readiness_line} is only read when {@link #READINESS_KIND} says
 * {@code console_line} -- the other two kinds probe a port after start. That is why the
 * static block REFUSES a line beside a kind that ignores it: the column default is
 * {@code port}, so a line written on an undeclared template used to be dead data and the
 * workload was stamped running the instant its container came up (2026-08-22 regression).
 */
public class InstanceTemplateModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_template");
    /** The instance template model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceTemplateModel> REF = ModelRef.of(InstanceTemplateModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a template is named by in an assistant's tools: "TP12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "TP"));

    static {
        AssistantNoun.declare(MODEL_ID, InstanceTemplateModel.class, "template");
    }

    /** {@link #REINSTALL_POLICY}: a reinstall keeps the instance's volumes and their data. */
    public static final String REINSTALL_PRESERVE = "preserve";

    /** {@link #REINSTALL_POLICY}: a reinstall wipes the volumes before the install step. */
    public static final String REINSTALL_CLEAR = "clear";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    // Catalog data authored by an operator (or imported): travels between installs in
    // the export format, so it is a plain string, never localized content.
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("template_name"))
        .build());

    public static final TextField DESCRIPTION = SCHEMA.addField(TextField.builder().name("description")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("description"))
        .help(HohenheimMicrocopy.HELP.of("template_description"))
        .build());

    // Same ONE discriminator as InstanceModel: the kind implies the runtime.
    public static final EnumField KIND = SCHEMA.addField(
        RegistryMemberField.builder("kind")
            .registry(InstanceKindRegistry.REGISTRY)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind"))
            .help(HohenheimMicrocopy.HELP.of("template_kind"))
            .build());

    // The settings BASELINE a created instance starts from (image, tag, command,
    // container_port, env, volumes, limits for docker_container). The image inside this
    // map is what template approval approves.
    public static final SchemaField SETTINGS = SCHEMA.addField(
        SchemaField.builder("settings")
            .schemaFrom("kind")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("settings"))
            .build());

    /** Operator-bumped catalog version, carried through export/import. */
    public static final IntegerField VERSION = SCHEMA.addField(
        IntegerField.builder().name("version")
            .defaultValue(1)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("template_version"))
            .help(HohenheimMicrocopy.HELP.of("template_version"))
            .build());

    /** Image the optional install step runs in (empty = no install step). */
    public static final StringField INSTALL_IMAGE = SCHEMA.addField(
        StringField.builder().name("install_image")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("install_image"))
            .help(HohenheimMicrocopy.HELP.of("install_image"))
            .build());

    /** Shell script of the install step, run with the instance's volumes and variables. */
    public static final TextField INSTALL_SCRIPT = SCHEMA.addField(
        TextField.builder().name("install_script")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("install_script"))
            .help(HohenheimMicrocopy.HELP.of("install_script"))
            .build());

    /**
     * In-place app update script (the community-scripts {@code update_script()}
     * capability): runs INSIDE the running instance through the same function-library
     * lane as the install script; empty = the template declares no update path.
     */
    public static final TextField UPDATE_SCRIPT = SCHEMA.addField(
        TextField.builder().name("update_script")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("update_script"))
            .help(HohenheimMicrocopy.HELP.of("update_script"))
            .build());

    /** The EXPLICIT reinstall data policy (never an implicit wipe). */
    public static final EnumField REINSTALL_POLICY = SCHEMA.addField(EnumField.builder("reinstall_policy")
        .value(REINSTALL_PRESERVE, v -> v.displayName("Preserve data").icon("shield")
            .label(HohenheimMicrocopy.REINSTALL_POLICY.of("preserve")).color(ColorHue.GREEN))
        .value(REINSTALL_CLEAR, v -> v.displayName("Clear data").icon("eraser")
            .label(HohenheimMicrocopy.REINSTALL_POLICY.of("clear")).color(ColorHue.RED))
        .defaultValue(REINSTALL_PRESERVE)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("reinstall_policy"))
        .help(HohenheimMicrocopy.HELP.of("reinstall_policy"))
        .build());

    /** Console line marking readiness. */
    public static final StringField READINESS_LINE = SCHEMA.addField(
        StringField.builder().name("readiness_line")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("readiness_line"))
            .help(HohenheimMicrocopy.HELP.of("readiness_line"))
            .build());

    /** Console command for a graceful stop. */
    public static final StringField STOP_COMMAND = SCHEMA.addField(
        StringField.builder().name("stop_command")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("stop_command"))
            .help(HohenheimMicrocopy.HELP.of("stop_command"))
            .build());

    /**
     * The runtime image ("yolk") this template layers its hooks over, or null when the
     * template's own {@code settings} name the image.
     *
     * AIDEV-NOTE: this is what stops every Node 22 image appearing twice (once per
     * template kind) -- a vocabulary duplication.
     * A template says "node-22 plus these hooks"; it does not re-declare node-22.
     */
    public static final IntegerField RUNTIME_IMAGE_ID = SCHEMA.addField(
        IntegerField.builder().name("runtime_image_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("runtime_image"))
            .help(HohenheimMicrocopy.HELP.of("template_runtime_image"))
            .build());

    /** The layered runtime image, declared so its delete can refuse while templates name it. */
    public static final BelongsTo<RuntimeImageModel> RUNTIME_IMAGE = SCHEMA.addRelation(
        BelongsTo.to(RuntimeImageModel.class)
            .name("runtime_image")
            .localKey(RUNTIME_IMAGE_ID)
            .remoteKey(RuntimeImageModel.ID)
            .build());

    /** Overrides the runtime image's default command; {@code \{$VAR\}} expanded at start. */
    public static final StringField START_COMMAND = SCHEMA.addField(
        StringField.builder().name("start_command")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("start_command"))
            .help(HohenheimMicrocopy.HELP.of("start_command"))
            .build());

    public static final EnumField READINESS_KIND = SCHEMA.addField(
        ReadinessKind.fieldBuilder("readiness_kind")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("readiness_kind"))
            .help(HohenheimMicrocopy.HELP.of("readiness_kind"))
            .build());

    /** The http path or port name {@link #READINESS_KIND} probes; unused by console_line. */
    public static final StringField READINESS_TARGET = SCHEMA.addField(
        StringField.builder().name("readiness_target")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("readiness_target"))
            .help(HohenheimMicrocopy.HELP.of("readiness_target"))
            .build());

    public static final EnumField STOP_KIND = SCHEMA.addField(
        StopKind.fieldBuilder("stop_kind")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("stop_kind"))
            .help(HohenheimMicrocopy.HELP.of("stop_kind"))
            .build());

    public static final IntegerField STOP_GRACE_SECONDS = SCHEMA.addField(
        IntegerField.builder().name("stop_grace_seconds").defaultValue(InstanceKindFields.STOP_GRACE_SECONDS)
            .suffix("s")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("stop_grace_seconds"))
            .help(HohenheimMicrocopy.HELP.of("stop_grace_seconds"))
            .build());

    // AIDEV-NOTE: there is deliberately NO console_kind column any more. The console
    // vocabulary (ConsoleKind) lives in the KIND SETTINGS, which every template carries as
    // its settings baseline, so an instance created without a template declares it the
    // same way one created from a template does; the column this model used to declare
    // was read by nothing and was dropped by M003_TemplateConsoleKindDropped.

    /**
     * When an operator approved this template for tenant selection; null = NOT
     * tenant-selectable. Every template starts unapproved -- authored AND imported --
     * so approval is ONE uniform gate instead of an origin-dependent special case.
     */
    public static final DateTimeField APPROVED_AT = SCHEMA.addField(
        DateTimeField.builder().name("approved_at")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("approved_at"))
            .build());

    /** The approving operator's principal id (accountability beside the timestamp). */
    public static final UuidField APPROVED_BY_USER_ID = SCHEMA.addField(
        UuidField.builder().name("approved_by_user_id").nullable(true).filterable(false).build());

    /** The {@link #SOURCE} the starter seeders stamp on the templates Hohenheim ships. */
    public static final String SOURCE_STARTER = "hohenheim:starter";

    /** Where an imported template came from (operator-supplied origin note); null = authored here. */
    public static final StringField SOURCE = SCHEMA.addField(
        StringField.builder().name("source")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("template_source"))
            .build());

    /** sha256 of the imported payload's canonical template body (verified at import). */
    public static final StringField SOURCE_CHECKSUM = SCHEMA.addField(
        StringField.builder().name("source_checksum").filterable(false).build());

    public static final DateTimeField IMPORTED_AT = SCHEMA.addField(
        DateTimeField.builder().name("imported_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(NAME);

        // THE readiness-declaration invariant. A readiness_line is matcher data for ONE
        // kind; stored beside any other it is silently never read, and the operator who
        // wrote "the log line that means ready" gets a workload stamped running before it
        // is. Refusing here is the only reading that cannot be missed -- the column
        // default is `port`, so silence is what an undeclared template gets for free.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) return;
            Row stored = StoredRows.of(Models.get(InstanceTemplateModel.class), row);
            Object line = row.afterWrite(READINESS_LINE, stored);
            if (line == null || line.toString().trim().isEmpty()) return;
            Object kind = row.afterWrite(READINESS_KIND, stored);
            if (ReadinessKind.forToken(kind == null ? null : kind.toString())
                    != ReadinessKind.CONSOLE_LINE) {
                throw Violations.ofField(READINESS_KIND.getName(), kind,
                    HohenheimMicrocopy.VIOLATIONS.of("readiness_line_needs_console_line"));
            }
        });
    }

    /** Every template, name order (catalog listings). */
    public List<Row> findAll() {
        return find().orderBy(NAME, SortOrder.ASC).all();
    }

    /** What a reader calls an instance template: a template, as the panel names it. */
    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("template", "templates", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sjabloon", "sjablonen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceTemplate"; }

    @Override
    public String getTableName() { return "instance_templates"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
