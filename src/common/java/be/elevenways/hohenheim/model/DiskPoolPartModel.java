package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One part of a disk pool: a range of each of its member drives that becomes one RAID 6 array with its own write
 * journal when it is built, as the planner laid it out.
 *
 * AIDEV-NOTE: {@link #BUILT}, {@link #STATE} and {@link #SYNC} are what the helper's {@code pool-read} last said of the
 * array {@code hoh-<pool>-p<number>}; an unbuilt part is a plan only. Its members are drives by serial, never where
 * the kernel put them. A linked master keeps a record of these rows.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class DiskPoolPartModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("disk_pool_part");
    /** The disk pool part model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DiskPoolPartModel> REF = ModelRef.of(DiskPoolPartModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();
    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField POOL_ID = SCHEMA.addField(IntegerField.builder().name("pool_id").build());

    /** Its number in the volume's order, from 1. */
    public static final IntegerField NUMBER = SCHEMA.addField(IntegerField.builder().name("number").build());

    /** The slice it lies in, in whole GiB of each member. */
    public static final LongField SLICE_LO_GIB = SCHEMA.addField(LongField.builder().name("slice_lo_gib").build());
    public static final LongField SLICE_HI_GIB = SCHEMA.addField(LongField.builder().name("slice_hi_gib").build());

    /** Where it starts and ends on each member, in MiB from the start of the pool's space there. */
    public static final LongField LO_MIB = SCHEMA.addField(LongField.builder().name("lo_mib").build());
    public static final LongField HI_MIB = SCHEMA.addField(LongField.builder().name("hi_mib").build());

    /** Its members, a JSON list of drive serials in the planner's order. */
    public static final TextField MEMBERS = SCHEMA.addField(TextField.builder().name("members").build());

    /** Whether its array exists, as the machine last told it. */
    public static final BooleanField BUILT = SCHEMA.addField(BooleanField.builder("built").defaultValue(false)
        .build());

    /** Its write journal's volume on the fast volume group, null while it has none. */
    public static final StringField JOURNAL_VOLUME = SCHEMA.addField(StringField.builder().name("journal_volume")
        .nullable(true).build());

    /** Its array's state as md says it ({@code clean}, {@code degraded}, ...), null while it is not built. */
    public static final StringField STATE = SCHEMA.addField(StringField.builder().name("state").nullable(true)
        .build());

    /** What md is doing on it ({@code resync 12.5%}), null when it is idle. */
    public static final StringField SYNC = SCHEMA.addField(StringField.builder().name("sync").nullable(true).build());

    /**
     * The UUID its array is made with, given before it is made: the helper knows the pool's arrays by it, never by
     * their name alone, so a foreign disk carrying an array of the same name is never stopped or assembled as ours.
     */
    public static final StringField ARRAY_UUID = SCHEMA.addField(StringField.builder().name("array_uuid")
        .nullable(true).build());

    /**
     * Its members as the machine last told them, a JSON object: {@code missing} the serials its array lacks now,
     * {@code back} those that came back and are being rebuilt; null while it is not built.
     */
    public static final TextField MEMBER_STATE = SCHEMA.addField(TextField.builder().name("member_state")
        .nullable(true).build());

    /** When its monthly array check last started. */
    public static final DateTimeField CHECKED_AT = SCHEMA.addField(DateTimeField.builder().name("checked_at")
        .nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What the machine reports is bookkeeping no change captures. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    /** @return one pool's parts in the volume's order */
    public @NonNull List<Row> findByPoolId(int poolId) {
        return find().noCache().where(POOL_ID.eq(poolId)).orderBy(NUMBER, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("pool part", "pool parts", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("pooldeel", "pooldelen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DiskPoolPart"; }
    @Override public String getTableName() { return "disk_pool_parts"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
