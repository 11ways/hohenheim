package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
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
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A declared app link: one app may reach another app of its server on named ports of it, over a link network of the
 * two (AppLinks).
 *
 * AIDEV-NOTE: the rows are the authority, as instance_databases' are: a pair without a row keeps no link network. Both
 * sides are OWNER records (an application, never its release), so a link outlives every deploy of either side.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class InstanceLinkModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_link");
    /** The app link model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceLinkModel> REF = ModelRef.of(InstanceLinkModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows: a person declares them (docs/cluster.md). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app that reaches. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .required().label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance")).build());

    /** The app that is reached. */
    public static final IntegerField TARGET_INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("target_instance_id").required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("app_link_target")).build());

    /** The reached app's ports, canonical ({@code 53/tcp 53/udp}): AppLinks.Ports reads and writes them. */
    public static final StringField PORTS = SCHEMA.addField(StringField.builder().name("ports").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("app_link_ports")).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    public static final BelongsTo<InstanceModel> INSTANCE = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("instance").localKey(INSTANCE_ID).remoteKey(InstanceModel.ID).build());

    public static final BelongsTo<InstanceModel> TARGET = SCHEMA.addRelation(
        BelongsTo.to(InstanceModel.class).name("target").localKey(TARGET_INSTANCE_ID).remoteKey(InstanceModel.ID)
            .build());

    /** A link's change is filed on the app that reaches. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));

    /** @return every link either app of the given ones is a side of, oldest first */
    public @NonNull List<Row> findTouching(@NonNull Collection<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return List.of();
        }
        return find().where(INSTANCE_ID.in(instanceIds)).or(TARGET_INSTANCE_ID.in(instanceIds))
            .orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the link from one app to another, or null */
    public @Nullable Row findPair(int instanceId, int targetInstanceId) {
        return find().where(INSTANCE_ID.eq(instanceId)).and(TARGET_INSTANCE_ID.eq(targetInstanceId)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app link", "app links", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-koppeling", "app-koppelingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "InstanceLink"; }
    @Override public String getTableName() { return "instance_links"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
