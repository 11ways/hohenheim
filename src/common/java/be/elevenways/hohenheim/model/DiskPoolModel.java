package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One disk pool of a server: its name, where it is mounted, its state as the machine last told it, and its planned and
 * built size.
 *
 * AIDEV-NOTE: the state is what the server's helper last READ ({@code DiskPools.observe}), never what an operation
 * assumed it made. Its parts are {@link DiskPoolPartModel}, an operation in flight is its {@link DiskPoolJournalModel}
 * row. A linked master keeps a record of these rows.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class DiskPoolModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("disk_pool");
    /** The disk pool model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DiskPoolModel> REF = ModelRef.of(DiskPoolModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a disk pool is named by in an assistant's tools: "PL1". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "PL"));
    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server it is on, which an assistant names by its code ({@code list kind=disk_pool of=S1}). */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id")
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(HostModel.MODEL_ID))).build());

    /** What its maker typed, unique per server and never translated: the {@code hoh-<name>-p<part>} of its arrays. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("disk_pool_name")).build());

    /** Where its filesystem is mounted on the server. */
    public static final StringField MOUNT_POINT = SCHEMA.addField(StringField.builder().name("mount_point").build());

    /**
     * Its type's token (the server's {@code DiskPoolTypes}): what it is made of and what may be done to it. A token
     * the running build does not know, or none, holds the pool as it is; rows from before types are {@code raid6}.
     */
    public static final StringField TYPE = SCHEMA.addField(StringField.builder().name("type").nullable(true)
        .build());

    /** Its state ({@code DiskPools.State}'s token). */
    public static final StringField STATE = SCHEMA.addField(StringField.builder().name("state").build());

    /** What its planned parts give, before the filesystem. */
    public static final LongField PLANNED_BYTES = SCHEMA.addField(LongField.builder().name("planned_bytes")
        .byteSize(ByteUnit.BYTE).build());

    /** What its built parts give, as the machine last told it. */
    public static final LongField BUILT_BYTES = SCHEMA.addField(LongField.builder().name("built_bytes")
        .byteSize(ByteUnit.BYTE).build());

    /** The height of a part it was planned with, in MiB. */
    public static final LongField PART_MIB = SCHEMA.addField(LongField.builder().name("part_mib").build());

    /** The size of each part's write journal on the fast volume group, in MiB. */
    public static final LongField JOURNAL_MIB = SCHEMA.addField(LongField.builder().name("journal_mib").build());

    /** When the machine last told its state. */
    public static final DateTimeField READ_AT = SCHEMA.addField(DateTimeField.builder().name("read_at").build());

    /**
     * How it stands as the machine last told it ({@code StorageHealth}'s token): healthy, degraded while a drive is
     * missing, unprotected with two missing, faulted when a part stopped; null while it is being made.
     */
    public static final StringField HEALTH = SCHEMA.addField(StringField.builder().name("health").nullable(true)
        .build());


    /** Whether it keeps a spare reserve: free space a failed drive is rebuilt onto by itself; null is no. */
    public static final BooleanField RESERVE = SCHEMA.addField(BooleanField.builder("reserve").nullable(true).build());

    /** What the reserve lacked at the last look (the volume holds more than one failure leaves), 0 when kept. */
    public static final LongField RESERVE_MISSING = SCHEMA.addField(LongField.builder().name("reserve_missing")
        .byteSize(ByteUnit.BYTE).nullable(true).build());

    /** Where its watcher stopped reading the kernel's log, journald's cursor; null before its first look. */
    public static final StringField LOG_CURSOR = SCHEMA.addField(StringField.builder().name("log_cursor")
        .nullable(true).build());

    /**
     * The blocks its watcher mended or found damaged in the last week, a JSON list of {@code file, part, member,
     * mended, at}, newest last and bounded: what its attention item and its read say.
     */
    public static final TextField DAMAGE = SCHEMA.addField(TextField.builder().name("damage").nullable(true).build());

    /** When its weekly scrub last started. */
    public static final DateTimeField SCRUBBED_AT = SCHEMA.addField(DateTimeField.builder().name("scrubbed_at")
        .nullable(true).build());

    /** The unit the planner counted its drives in, in MiB: null for a GiB, smaller only for a drill's pool. */
    public static final LongField UNIT_MIB = SCHEMA.addField(LongField.builder().name("unit_mib").nullable(true)
        .build());

    /**
     * How many paths a pool of drives as they are holds as files on two of its drives with other content, as last
     * counted (when it was made, and when a drive joined again); null for a pool that counts none.
     */
    public static final LongField CONFLICTS = SCHEMA.addField(LongField.builder().name("conflicts").nullable(true)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What the machine reports is bookkeeping; the operations that change a pool are recorded on its server. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    static {
        AssistantNoun.declare(MODEL_ID, DiskPoolModel.class, "disk_pool");
    }

    /** @return one server's pools, oldest first */
    public @NonNull List<Row> findByServerId(int serverId) {
        return find().noCache().where(SERVER_ID.eq(serverId)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the server's pool of that name, null for none */
    public @Nullable Row findNamed(int serverId, @NonNull String name) {
        return find().noCache().where(SERVER_ID.eq(serverId)).and(NAME.eq(name)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("disk pool", "disk pools", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("schijfpool", "schijfpools", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DiskPool"; }
    @Override public String getTableName() { return "disk_pools"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // The state decides what an operation and a settle do next: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
