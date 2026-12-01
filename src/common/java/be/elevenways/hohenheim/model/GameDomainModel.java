package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.OptimisticLockingBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A game address: one domain record aimed at one backend app through one proxy app, MATERIALIZED as a forced host
 * of the proxy's file (the backend's own name on the proxy, then the address's fallbacks) and generated SRV/A rows in
 * the DNS tier. The backend's name and port on the proxy are its {@link GameProxyBackendModel} entry's.
 *
 * AIDEV-NOTE: deliberately NO capability vocabulary of its own (the SiteDomainModel
 * precedent): authority over a mapping is fully derived from its two sides -- manage on
 * the domain's parent site AND manage on both instances -- enforced in GameDomains, the
 * one write funnel. A second grant surface here would be a second, disagreeing owner.
 */
public class GameDomainModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("game_domain");
    /** The game domain model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<GameDomainModel> REF = ModelRef.of(GameDomainModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a game address is named by in an assistant's tools: "GD12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "GD"));

    static {
        AssistantNoun.declare(MODEL_ID, GameDomainModel.class, "game_address");
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField SITE_DOMAIN_ID = SCHEMA.addField(
        IntegerField.builder().name("site_domain_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_domain"))
            .help(HohenheimMicrocopy.HELP.of("game_domain")).build());

    public static final IntegerField BACKEND_INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("backend_instance_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_backend"))
            .help(HohenheimMicrocopy.HELP.of("game_backend")).build());

    /** The proxy app, which an assistant names by its code ({@code list kind=game_address of=AP12}). */
    public static final IntegerField PROXY_INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("proxy_instance_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_proxy"))
            .help(HohenheimMicrocopy.HELP.of("game_proxy"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());

    /**
     * The names of the proxy's backends players fall back to, in order, when the address's own backend is down: the
     * forced host's list after that backend's own name.
     */
    public static final ListField<String> FALLBACKS = SCHEMA.addField(
        ListField.builder(StringField.builder().name("fallback").build()).name("fallbacks")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_address_fallbacks"))
            .help(HohenheimMicrocopy.HELP.of("game_address_fallbacks")).build());

    public static final BooleanField ENABLED = SCHEMA.addField(
        BooleanField.builder("enabled").defaultValue(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("enabled"))
            .help(HohenheimMicrocopy.HELP.of("game_address_enabled")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    /** The lock an admin edit is reviewed against: a concurrent change refuses as stale instead of being lost. */
    public static final OptimisticLockingBehaviour LOCKING = SCHEMA.addBehaviour(OptimisticLockingBehaviour.create());
    public static final IntegerField VERSION = LOCKING.versionField();

    public static final BelongsTo<SiteDomainModel> DOMAIN = SCHEMA.addRelation(
        BelongsTo.to(SiteDomainModel.class).name("domain")
            .localKey(SITE_DOMAIN_ID).remoteKey(SiteDomainModel.ID).build());

    public static final BelongsTo<InstanceModel> BACKEND = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("backend")
            .localKey(BACKEND_INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    public static final BelongsTo<InstanceModel> PROXY = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("proxy")
            .localKey(PROXY_INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    /** All mappings routed through one proxy instance, stable order. */
    public List<Row> findByProxyId(int proxyInstanceId) {
        return find().where(PROXY_INSTANCE_ID.eq(proxyInstanceId))
            .orderBy(ID, SortOrder.ASC).all();
    }

    /** All mappings whose backend OR proxy is the given instance. */
    public List<Row> findByInstanceId(int instanceId) {
        return find().where(BACKEND_INSTANCE_ID.eq(instanceId))
            .or(PROXY_INSTANCE_ID.eq(instanceId))
            .orderBy(ID, SortOrder.ASC).all();
    }

    /** All mappings bound to one domain record. */
    public List<Row> findBySiteDomainId(int siteDomainId) {
        return find().where(SITE_DOMAIN_ID.eq(siteDomainId))
            .orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("game domain", "game domains", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("speldomein", "speldomeinen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "GameDomain"; }
    @Override public String getTableName() { return "game_domains"; }
    @Override public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
