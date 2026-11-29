package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.behaviour.TreeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One backend app on a proxy app, by the name the proxy knows it by: a {@code [servers]} entry of the proxy's file,
 * with or without a game address routed to it.
 *
 * AIDEV-NOTE: the proxy's order of its backends is a TreeBehaviour position (dense per proxy, the proxy is the scope),
 * so Move up and Move down are core's TreeOrderOperations; the parent column exists because the tree needs one and is
 * never set (GameProxyBackends refuses it), every backend is a root of its proxy's list. The try order is that order
 * over the backends whose TRIED is on. The name is the operator's: the proxy's plugins key on it, so nothing renames
 * a stored one. Its rules (grammar, uniqueness, same host, a fixed pair) are GameProxyBackends', installed on this
 * schema, so every write path answers to them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class GameProxyBackendModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("game_proxy_backend");
    /** The proxy backend model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<GameProxyBackendModel> REF = ModelRef.of(GameProxyBackendModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a proxy backend is named by in an assistant's tools: "GB4". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "GB"));

    static {
        AssistantNoun.declare(MODEL_ID, GameProxyBackendModel.class, "proxy_backend");
    }

    /** The port a backend is reached on when nobody says another: Minecraft's own. */
    public static final int DEFAULT_PORT = 25565;

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The proxy app, which an assistant names by its code ({@code list kind=proxy_backend of=AP12}). */
    public static final IntegerField PROXY_INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("proxy_instance_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_proxy"))
            .help(HohenheimMicrocopy.HELP.of("game_proxy"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());

    public static final IntegerField BACKEND_INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("backend_instance_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_backend"))
            .help(HohenheimMicrocopy.HELP.of("proxy_backend_app"))
            .build());

    /** The name the proxy and its plugins know the backend by; empty on a create takes one from the app's name. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("proxy_backend_name"))
        .help(HohenheimMicrocopy.HELP.of("proxy_backend_name"))
        .build());

    public static final IntegerField PORT = SCHEMA.addField(
        IntegerField.builder().name("port").defaultValue(DEFAULT_PORT)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_backend_port"))
            .help(HohenheimMicrocopy.HELP.of("game_backend_port")).build());

    /** Whether players without a forced host are tried on it, in the proxy's order. */
    public static final BooleanField TRIED = SCHEMA.addField(
        BooleanField.builder("tried").defaultValue(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("proxy_backend_tried"))
            .help(HohenheimMicrocopy.HELP.of("proxy_backend_tried")).build());

    /** Never set: the tree's parent column (see the class note). */
    public static final IntegerField PARENT_ID = SCHEMA.addField(IntegerField.builder().name("parent_id").build());

    /** The backend's place in its proxy's order, 0 first. */
    public static final IntegerField POSITION = SCHEMA.addField(
        IntegerField.builder().name("position")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("proxy_backend_position"))
            .help(HohenheimMicrocopy.HELP.of("proxy_backend_position")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<InstanceModel> PROXY = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("proxy")
            .localKey(PROXY_INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    public static final BelongsTo<InstanceModel> BACKEND = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("backend")
            .localKey(BACKEND_INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    /** THE proxy's order: one list per proxy. */
    public static final TreeBehaviour ORDER = SCHEMA.addBehaviour(TreeBehaviour.builder(PARENT_ID)
        .position(POSITION).scope(PROXY_INSTANCE_ID).build());

    /** @return the proxy's backends in its order */
    public @NonNull List<Row> findByProxyId(int proxyInstanceId) {
        return find().where(PROXY_INSTANCE_ID.eq(proxyInstanceId))
            .orderBy(POSITION, SortOrder.ASC).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return every backend whose proxy or backend app is the given one */
    public @NonNull List<Row> findByInstanceId(int instanceId) {
        return find().where(PROXY_INSTANCE_ID.eq(instanceId)).or(BACKEND_INSTANCE_ID.eq(instanceId))
            .orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the backend app's entry on the proxy, or null */
    public @Nullable Row findPair(int proxyInstanceId, int backendInstanceId) {
        return find().where(PROXY_INSTANCE_ID.eq(proxyInstanceId))
            .and(BACKEND_INSTANCE_ID.eq(backendInstanceId)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("proxy backend", "proxy backends", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("proxy-backend", "proxy-backends", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "GameProxyBackend"; }
    @Override public String getTableName() { return "game_proxy_backends"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /** A backend's change is filed on its proxy. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(PROXY_INSTANCE_ID)));
}
