package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One drive of a pool of drives as they are: the Btrfs filesystem it came with, where it stands in the join, and
 * whether it is in the pool or left out of it on purpose.
 *
 * AIDEV-NOTE: what parts are to a RAID 6 pool, members are to a pool of drives as they are; there is no second pool
 * model. The drive is known by its serial and its filesystem by its UUID, by which the helper mounts it; the join
 * shows the copy of a path on the member with the lowest {@link #NUMBER} first, so a member that comes back after
 * the pool was opened without it is numbered after every other. A linked master keeps a record of these rows.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class DiskPoolMemberModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("disk_pool_member");
    /** The disk pool member model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DiskPoolMemberModel> REF = ModelRef.of(DiskPoolMemberModel.class, MODEL_ID);

    /** A member in the join, or waited for while it is away. */
    public static final String STATE_IN = "in";

    /** A member the pool was opened without on purpose: it joins again, last, once it is back. */
    public static final String STATE_LEFT_OUT = "left_out";

    public static final Schema SCHEMA = new Schema();
    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField POOL_ID = SCHEMA.addField(IntegerField.builder().name("pool_id").build());

    /** Its place in the join, from 1: the member numbered lowest shows its copy of a path on two members. */
    public static final IntegerField NUMBER = SCHEMA.addField(IntegerField.builder().name("number").build());

    /** The drive's serial. */
    public static final StringField SERIAL = SCHEMA.addField(StringField.builder().name("serial").build());

    /** Where its filesystem lies: 0 the whole disk, 1 its first partition. */
    public static final IntegerField PARTITION = SCHEMA.addField(IntegerField.builder().name("partition_number")
        .build());

    /** Its filesystem's UUID, by which it is mounted. */
    public static final StringField FS_UUID = SCHEMA.addField(StringField.builder().name("fs_uuid").build());

    /** Its filesystem's label as it came, never translated; null for none. */
    public static final StringField LABEL = SCHEMA.addField(StringField.builder().name("label").nullable(true)
        .build());

    /** {@link #STATE_IN} or {@link #STATE_LEFT_OUT}; any other token is held as left out. */
    public static final StringField STATE = SCHEMA.addField(StringField.builder().name("state").build());

    /** Its filesystem's size, as the last look read it. */
    public static final LongField SIZE_BYTES = SCHEMA.addField(LongField.builder().name("size_bytes")
        .byteSize(ByteUnit.BYTE).nullable(true).build());

    /** What its filesystem holds, as the last look read it. */
    public static final LongField USED_BYTES = SCHEMA.addField(LongField.builder().name("used_bytes")
        .byteSize(ByteUnit.BYTE).nullable(true).build());

    /** How many files lay beside its top folders when it was taken: they stay there, in no folder. */
    public static final IntegerField LOOSE = SCHEMA.addField(IntegerField.builder().name("loose").nullable(true)
        .build());

    /** Since when a look found it away, null while it is there. */
    public static final DateTimeField AWAY_SINCE = SCHEMA.addField(DateTimeField.builder().name("away_since")
        .nullable(true).build());

    /** When the pool was opened without it, null while it is in. */
    public static final DateTimeField LEFT_OUT_AT = SCHEMA.addField(DateTimeField.builder().name("left_out_at")
        .nullable(true).build());

    /** When it last joined again after it was left out, null for never. */
    public static final DateTimeField BACK_AT = SCHEMA.addField(DateTimeField.builder().name("back_at")
        .nullable(true).build());

    /** When its files were last checked, null for never. */
    public static final DateTimeField CHECKED_AT = SCHEMA.addField(DateTimeField.builder().name("checked_at")
        .nullable(true).build());

    /**
     * When it went away while the pool was open (its udev mark, else the look that found it), null while it is there:
     * what was written to it in its last seconds may be lost (D1 E7: about 30 s accepted, then the kernel's abort).
     */
    public static final DateTimeField LOST_AT = SCHEMA.addField(DateTimeField.builder().name("lost_at")
        .nullable(true).build());

    /**
     * How many folders lay at its root beside the pool's own when it was last read mounted, null before that: a top
     * folder whose move into the pool's folder was lost (the drive went away before the move was written) shows in no
     * folder of the pool.
     */
    public static final IntegerField OUTSIDE = SCHEMA.addField(IntegerField.builder().name("outside").nullable(true)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What the machine reports is bookkeeping no change captures. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    /** @return one pool's members in the join's order */
    public @NonNull List<Row> findByPoolId(int poolId) {
        return find().noCache().where(POOL_ID.eq(poolId)).orderBy(NUMBER, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("pool drive", "pool drives", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("poolschijf", "poolschijven", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DiskPoolMember"; }
    @Override public String getTableName() { return "disk_pool_members"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
