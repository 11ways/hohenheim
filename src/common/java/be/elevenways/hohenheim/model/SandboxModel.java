package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A short-lived task sandbox of one app: a confined container with a private working folder, on the app's server.
 *
 * AIDEV-NOTE: a sandbox is no data. No backup, snapshot or move carries it, and an app's trash, delete or move
 * destroys its sandboxes first (Sandboxes.destroyAllOf). The row lives exactly as long as its container: a destroy
 * marks it {@link #STATE_REMOVING} and deletes it only once its container and working folder are gone, so its memory
 * stays charged to the app and its server until then, and the sweep retries a removal that failed. The app and the
 * server it names refuse their own delete while it is there (RESTRICT): they destroy their sandboxes first.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SandboxModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("sandbox");
    /** The sandbox model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SandboxModel> REF = ModelRef.of(SandboxModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a sandbox is named by in an assistant's tools: "SB12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SB"));

    static {
        AssistantNoun.declare(MODEL_ID, SandboxModel.class, "sandbox");
    }

    /** Made and not yet started: its container or working folder may still be missing. */
    public static final String STATE_STARTING = "starting";
    /** Its container runs and takes commands. */
    public static final String STATE_READY = "ready";
    /** Being removed: its container or working folder is still to go; it takes no command. */
    public static final String STATE_REMOVING = "removing";
    /** A computer that is not running: its disk stays, it holds no memory, and a command or file starts it first. */
    public static final String STATE_STOPPED = "stopped";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the sandbox belongs to, which an assistant names by its code ({@code list kind=sandbox of=AP12}). */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
        .build());

    /** The server it runs on: its app's server when it was made. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_server")).build());

    /** How it is confined: a member of SandboxRuntimes, by its token. */
    public static final StringField RUNTIME = SCHEMA.addField(StringField.builder().name("runtime")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_runtime")).build());

    /** The image it runs, as the installation's list names it, digest included. */
    public static final StringField IMAGE = SCHEMA.addField(StringField.builder().name("image")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_image")).build());

    public static final IntegerField MEMORY_MB = SCHEMA.addField(IntegerField.builder().name("memory_mb")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_memory_mb")).suffix("MB").build());

    /** Its CPU share in percent of one core. */
    public static final IntegerField CPU_PERCENT = SCHEMA.addField(IntegerField.builder().name("cpu_percent")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_cpu_percent")).suffix("%").build());

    public static final IntegerField PIDS = SCHEMA.addField(IntegerField.builder().name("pids")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_pids")).build());

    /** The size of its working folder. */
    public static final IntegerField WORK_MB = SCHEMA.addField(IntegerField.builder().name("work_mb")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_work_mb")).suffix("MB").build());

    /** What it holds against its server's memory, stamped by the ledger (SandboxCapacity). */
    public static final IntegerField CAPACITY_MB = SCHEMA.addField(IntegerField.builder().name("capacity_mb").build());

    /** {@link #STATE_STARTING}, {@link #STATE_READY} or {@link #STATE_REMOVING}. */
    public static final StringField STATE = SCHEMA.addField(StringField.builder().name("state")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_state")).build());

    /** How many processes its memory limit killed so far, as its own cgroup counts them. */
    public static final IntegerField MEMORY_KILLS = SCHEMA.addField(IntegerField.builder().name("memory_kills")
        .build());

    /** The end of its last command or file transfer; the idle sweep destroys it this long after. */
    public static final DateTimeField LAST_USED_AT = SCHEMA.addField(DateTimeField.builder().name("last_used_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_last_used_at")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** Its tier, a member of SandboxTiers by its token; null is a task, as every row made before tiers is. */
    public static final StringField TIER = SCHEMA.addField(StringField.builder().name("tier")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_tier")).build());

    /** The system container a computer is (instances.id), owned by the sandbox's app; null for a task. */
    public static final IntegerField COMPUTER_ID = SCHEMA.addField(IntegerField.builder().name("computer_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_computer"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
        .build());

    /** The network it is on, a member of SandboxNetworks by its token; null is none, as a task's always is. */
    public static final StringField NETWORK = SCHEMA.addField(StringField.builder().name("network")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_network")).build());

    /** A computer's root disk; null for a task, which has no disk of its own. */
    public static final IntegerField DISK_GB = SCHEMA.addField(IntegerField.builder().name("disk_gb")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_disk_gb")).suffix("GB").build());

    /** A sandbox's history is its making, filed on its app; its use and the ledger's stamp are no change of it. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(CAPACITY_MB, STATE, MEMORY_KILLS, LAST_USED_AT)
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));

    static {
        SCHEMA.setDisplayFields(IMAGE);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("sandbox", "sandboxes", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sandbox", "sandboxen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public IntegerField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "Sandbox"; }
    @Override public String getTableName() { return "sandboxes"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // The sweep and the exec lease read it as it is now, never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
