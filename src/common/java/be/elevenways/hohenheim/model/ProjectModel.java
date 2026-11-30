package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.HasMany;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A project: the hierarchical OWNER tier (open decision 7, decided). A project's
 * identity as an owner is its zenit-auth permission GROUP ({@link #GROUP_ID}) --
 * a record belongs to the project when its {@code manage} grant is held by the
 * subject {@code group:<group_id>}, so ownership stays entirely grant-derived
 * (sameOwner, quota buckets, placement and the released-claim ledger all keep
 * answering from HohenheimAccess.manageSubjectsOf). Membership is the framework's
 * one group-membership walk: a positive {@code group.<slug>} grant on the user.
 *
 * AIDEV-NOTE: there is deliberately NO project_id column on any owned record and
 * NO owner column here -- a foreign key would be a second ownership authority
 * beside the grants, the exact "projects bolted onto URLs" failure.
 * "Which records are in project P" is a grant query (Projects.projectOf).
 */
public class ProjectModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("project");
    /** The project model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<ProjectModel> REF = ModelRef.of(ProjectModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a project is named by in an assistant's tools: "PR12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "PR"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** Never localized: a project name is user data, like instance and server names. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project_name"))
        .help(HohenheimMicrocopy.HELP.of("project_title"))
        .build());

    public static final TextField DESCRIPTION = SCHEMA.addField(TextField.builder().name("description")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project_description"))
        .help(HohenheimMicrocopy.HELP.of("project_about"))
        .build());

    /**
     * The zenit-auth permission group that IS this project's owner subject. Stamped by
     * the server-side write hook at create (ProjectGuards) and immutable afterwards --
     * membership grants reference the group's slug, so it may never be swapped.
     */
    public static final UuidField GROUP_ID = SCHEMA.addField(
        UuidField.builder().name("group_id").build());

    /**
     * Whether the project's people may give a database a server of its own (a dedicated database), which takes memory
     * of the project's; written by the operator's "What it may use" alone (ProjectAllowances).
     */
    public static final BooleanField OWN_DATABASE_SERVERS = SCHEMA.addField(
        BooleanField.builder("own_database_servers").defaultValue(false)
            .label(HohenheimMicrocopy.PROJECT.of("allowance_own_servers"))
            .help(HohenheimMicrocopy.PROJECT.of("allowance_own_servers_help"))
            .build());

    /**
     * Whether the project's people may make databases at all, on unless the operator switched it off; off keeps the
     * allowed servers, the defaults and {@link #OWN_DATABASE_SERVERS} as they are (ProjectAllowances.Databases).
     */
    public static final BooleanField MAY_MAKE_DATABASES = SCHEMA.addField(
        BooleanField.builder("may_make_databases").defaultValue(true)
            .label(HohenheimMicrocopy.PROJECT.of("allowance_databases_may"))
            .help(HohenheimMicrocopy.PROJECT.of("allowance_databases_may_help"))
            .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final HasMany<EnvironmentModel> ENVIRONMENTS = SCHEMA.addRelation(
        HasMany.to(EnvironmentModel.class)
            .name("environments")
            .localKey(ID)
            .remoteKey(EnvironmentModel.PROJECT_ID)
            .build());

    static {
        SCHEMA.setDisplayFields(NAME);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("project", "projects", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("project", "projecten", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "Project"; }
    @Override public String getTableName() { return "projects"; }
    @Override public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
