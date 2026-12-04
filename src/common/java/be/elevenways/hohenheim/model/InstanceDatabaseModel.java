package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Attaches a managed database to an INSTANCE: the workload receives the database's
 * connection details as environment variables derived at deploy time (never stored), and
 * they substitute into {@code command}, {@code cloud_init} and config files as
 * {@code {{PREFIX_PASSWORD}}} tokens. {@code env_prefix} names the variable family
 * ({@code DB} gives {@code DB_HOST}, ...); the instance's oldest link is the primary one
 * and additionally emits {@code DATABASE_URL}.
 *
 * AIDEV-NOTE: this is THE database-attachment table, and it used to have a site-keyed twin
 * ({@code site_databases}). The re-key deleted that twin along with the record it hung
 * off: a site runs nothing, so nothing can be injected into it. The owner may still differ
 * from the CONSUMER -- an application owns its links while its serving release consumes
 * them -- which {@code InstanceDatabaseNetworks} resolves, and which is why the link
 * network is named after the owner rather than after whichever container is up.
 */
public class InstanceDatabaseModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_database");
    /** The instance database model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceDatabaseModel> REF = ModelRef.of(InstanceDatabaseModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code an app's database link is named by in an assistant's tools: "DL12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "DL"));

    static {
        AssistantNoun.declare(MODEL_ID, InstanceDatabaseModel.class, "app_database");
    }

    /** Default {@link #ENV_PREFIX} when none is given; the site lane's spelling. */
    public static final String DEFAULT_PREFIX = "DB";

    /**
     * What an env prefix may look like: it becomes a variable name, so a letter then
     * letters/digits/underscores. THE one home, shared by the attachment form and a
     * template's declared database ({@code InstanceTemplateDatabaseModel}).
     */
    public static final String PREFIX_PATTERN = "[A-Za-z][A-Za-z0-9_]*";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance")).build());
    public static final IntegerField DATABASE_ID = SCHEMA.addField(
        IntegerField.builder().name("database_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database")).build());

    /** The attached workload, declared so a database delete can ask which live ones still hold it. */
    public static final BelongsTo<InstanceModel> INSTANCE = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class)
            .name("instance")
            .localKey(INSTANCE_ID)
            .remoteKey(InstanceModel.ID)
            .build());

    /** The attached database, declared so its delete takes the links along (InstanceDatabaseLinks). */
    public static final BelongsTo<DatabaseModel> DATABASE = SCHEMA.addRelation(
        BelongsTo.to(DatabaseModel.class)
            .name("database")
            .localKey(DATABASE_ID)
            .remoteKey(DatabaseModel.ID)
            .build());
    public static final StringField ENV_PREFIX = SCHEMA.addField(
        StringField.builder().name("env_prefix")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("env_prefix"))
            .help(HohenheimMicrocopy.HELP.of("env_prefix"))
            .build());
    /**
     * The database's credential generation ({@link DatabaseModel#CREDENTIAL_GENERATION}) the attached workload was
     * last deployed with, null for none recorded (read as 0). Written by the deploy that derived the environment; a
     * lower number than the database's means a password change the running workload does not have.
     */
    public static final IntegerField DEPLOYED_GENERATION = SCHEMA.addField(
        IntegerField.builder().name("deployed_generation").filterable(false).build());

    /** @return the generation this link was last deployed with, none recorded being 0 */
    public static int deployedGenerationOf(Row link) {
        Integer generation = link.get(DEPLOYED_GENERATION);
        return generation == null ? 0 : generation;
    }
    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    /** All links for an instance, oldest first (the first one is the primary link). */
    public List<Row> findByInstanceId(Integer instanceId) {
        return find()
            .where(INSTANCE_ID.eq(instanceId))
            .orderBy(ID, SortOrder.ASC)
            .all();
    }

    /** All links pointing at a database. */
    public List<Row> findByDatabaseId(Integer databaseId) {
        return findAll(DATABASE_ID, databaseId);
    }

    /** The links of a database whose instance exists and is out of the trash: the ones a workload consumes. */
    public List<Row> findOfLiveInstances(Integer databaseId) {
        return find()
            .where(DATABASE_ID.eq(databaseId))
            // A relation hop runs no find hook, so the trash half is spelled (by the behaviour).
            .where(Criteria.related(INSTANCE, InstanceModel.SOFT_DELETE.isNotTrashed()))
            .all();
    }

    /** The links whose instance record no longer exists at all; one in the trash still exists. */
    public List<Row> findOrphaned() {
        // A relation hop runs no find hook, so an instance in the trash counts as existing.
        return find().where(Criteria.not(Criteria.related(INSTANCE))).all();
    }

    static {
        // The env prefix names the variable family this link injects, which is the only
        // thing distinguishing two databases attached to one instance. It is the title only where the two sides
        // cannot be named (resolveDisplayTitles).
        SCHEMA.setDisplayFields(ENV_PREFIX);
    }

    /** "{database} on {instance}", the words a link is titled by. */
    private static final Microcopy TITLE = HohenheimMicrocopy.INSTANCE_DATABASE.of("record_title");

    /**
     * A link is titled by its two sides, its database and its app ("shop-db on shop-web"), in every list, read and
     * picker; the env prefix alone titled every link "DB", and one without a prefix "InstanceDatabase #3".
     *
     * AIDEV-NOTE: the title of every surface that reads a model's titles (a tool's list and read, a picker). The sides
     * of a page of links are titled in one read per side through that side's record source, as the reader may read it
     * (referencedTitles, as EnvironmentModel names its project); a link whose side the reader may not read, and every
     * title asked without a reader, keeps its display field. The panel's record title names the two sides itself
     * (InstanceAttachmentParts.linkTitle), since the panel can ask it without a reader.
     *
     * @return per row, null when neither the sides nor a display field name it, so the pk fallback applies
     */
    @Override
    public @NonNull List<@Nullable String> resolveDisplayTitles(@NonNull List<Row> rows, @Nullable LocaleChain chain,
                                                                @Nullable AccessContext reader) {
        Map<String, String> databases = sideTitles(rows, DATABASE_ID, DatabaseModel.MODEL_ID, chain, reader);
        Map<String, String> instances = sideTitles(rows, INSTANCE_ID, InstanceModel.MODEL_ID, chain, reader);
        List<@Nullable String> titles = new ArrayList<>(rows.size());
        for (Row row : rows) {
            String database = databases.get(String.valueOf((Object) row.get(DATABASE_ID)));
            String instance = instances.get(String.valueOf((Object) row.get(INSTANCE_ID)));
            if (database == null || instance == null || reader == null) {
                titles.add(super.resolveDisplayTitle(row, chain));
                continue;
            }
            MessageResolver resolver = reader.messageResolver();
            titles.add(TITLE.withArg("database", database).withArg("instance", instance)
                .resolve(chain != null ? chain : reader.locales(),
                    resolver != null ? resolver : MessageResolvers.getDefault()));
        }
        return titles;
    }

    /** @return per key of one side of these links, its title as the reader may read it; none without a reader */
    private static @NonNull Map<String, String> sideTitles(@NonNull List<Row> rows, @NonNull IntegerField side,
                                                           @NonNull Identifier model, @Nullable LocaleChain chain,
                                                           @Nullable AccessContext reader) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row row : rows) {
            Integer id = row.get(side);
            if (id != null) {
                ids.add(id);
            }
        }
        return reader == null ? Map.of() : RecordSourceRegistry.INSTANCE.referencedTitles(model, ids, chain, reader);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app database", "app databases", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-database", "app-databases", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceDatabase"; }

    @Override
    public String getTableName() { return "instance_databases"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Keyed by the instance a link attaches, so its Deploys tab hears its own databases' links only. */
    @Override
    public List<Field<?, ?>> getChangeKeyFields() { return List.of(INSTANCE_ID); }

    /** A database link's change is filed on its instance. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));
}
