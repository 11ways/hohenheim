package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A RUNNING database engine process on one host that serves many managed databases
 * as logical databases with their own credentials -- the container a
 * {@link DatabaseModel#PLACEMENT_SHARED shared} record lives in. Operator-owned; it
 * owns a {@code hohenheim:database_container} instance exactly like a dedicated
 * database record does, and is booked against the host once.
 *
 * AIDEV-NOTE: the engine-KIND vocabulary and the status vocabulary are
 * {@link DatabaseModel}'s (its two field builders); nothing here re-spells a token.
 * Root credentials are the controller's alone: readiness, logical-database creation,
 * dumps and restores use them, a workload only ever sees its own database's user.
 */
public class DatabaseEngineModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("database_engine");
    /** The database engine model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DatabaseEngineModel> REF = ModelRef.of(DatabaseEngineModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a database engine is named by in an assistant's tools: "DE12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "DE"));

    static {
        // The board calls it a database server; tools and kinds named database_engine before keep answering.
        AssistantNoun.declare(MODEL_ID, DatabaseEngineModel.class, "database_server", "database_engine");
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("database_engine_name"))
        .build());
    public static final EnumField ENGINE = SCHEMA.addField(DatabaseModel.engineFieldBuilder("engine")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("engine"))
        .help(HohenheimMicrocopy.HELP.of("engine"))
        .build());
    public static final StringField IMAGE = SCHEMA.addField(StringField.builder().name("image")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image"))
        .help(HohenheimMicrocopy.HELP.of("image"))
        .build());
    /** The host the engine container runs on: a {@code servers.id} FK, never a name. */
    public static final IntegerField HOST_ID = SCHEMA.addField(IntegerField.builder().name("server_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("server"))
        .help(HohenheimMicrocopy.HELP.of("server"))
        .build());
    public static final StringField ROOT_USER = SCHEMA.addField(StringField.builder().name("root_user")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("root_user"))
        .help(HohenheimMicrocopy.HELP.of("database_engine_root_user"))
        .build());
    public static final StringField ROOT_PASSWORD = SCHEMA.addField(StringField.builder()
        .name("root_password")
        .secret()
        .encrypted()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("root_password"))
        .help(HohenheimMicrocopy.HELP.of("database_engine_root_password"))
        .build());
    public static final IntegerField MEMORY_LIMIT_MB = SCHEMA.addField(InstanceKindFields.memoryLimit());
    public static final DoubleField CPU_LIMIT = SCHEMA.addField(InstanceKindFields.cpuLimit());
    public static final EnumField STATUS = SCHEMA.addField(
        DatabaseModel.statusFieldBuilder("status").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("status")).build());
    public static final TextField FAILURE_REASON = SCHEMA.addField(TextField.builder()
        .name("failure_reason")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("failure_reason"))
        .help(HohenheimMicrocopy.HELP.of("database_failure_reason"))
        .filterable(false)
        .build());
    /**
     * Whether every project may be allowed this database server (the operator's "Everyone may use it"). Off, only
     * the operator sees it and the one project allowed it (ProjectAllowances), whose it then is: that project's new
     * databases of its kind go to it, and no other project sees it on any list, form or tool.
     *
     * AIDEV-NOTE: the one fact of the server's audience beside the grants; WHICH project a server that is not for
     * everyone belongs to is the project allowed it, never a column, so the two cannot disagree.
     */
    public static final BooleanField FOR_EVERYONE = SCHEMA.addField(BooleanField.builder("for_everyone")
        .defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("for_everyone"))
        .help(HohenheimMicrocopy.HELP.of("database_server_for_everyone"))
        .build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        // The name is the data-volume key and a Docker object name, like a database's.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !row.has(NAME.getName())) {
                return;
            }
            Object name = row.get(NAME.getName());
            if (name != null) {
                DatabaseModel.requireValidName(NAME.getName(), name);
            }
        });
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.get(ID) == null && row.get(HOST_ID) == null) {
                row.set(HOST_ID, HostModel.localHostId());
            }
        });
    }

    /**
     * The machine's general database server of this kind on this host: one for everyone, the oldest when there are
     * several; null when the host has none yet. A server that belongs to a project is never the general one.
     */
    public Row findOnHost(int serverId, String engineToken) {
        return find().where(HOST_ID.eq(serverId)).where(ENGINE.eq(engineToken)).where(FOR_EVERYONE.eq(true))
            .orderBy(ID, SortOrder.ASC).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("database server", "database servers", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("databaseserver", "databaseservers", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "DatabaseEngine"; }

    @Override
    public String getTableName() { return "database_engines"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
