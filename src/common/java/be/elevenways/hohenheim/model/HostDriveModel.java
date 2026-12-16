package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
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
 * One whole disk of a server, known by what it is (its serial, else its WWN; a disk reporting neither by its kernel
 * name, the stated fallback) and never by where the kernel put it when it says what it is: its
 * inventory as the storage sweep last read it, the bay it was last seen in, what it holds, and when Hohenheim last
 * started each of its self-tests.
 *
 * AIDEV-NOTE: its health is NOT here: the server's storage reading ({@code HostStorage}, the host record's
 * {@code storage_health}) keys each drive by the same {@link #IDENTITY} and is the one home of its state, its reason
 * and its alert latch; the page and the tool join the two by identity. A drive the sweep no longer lists keeps its row
 * with {@link #MISSING_SINCE}, so one that returns keeps its self-test dates. The sweep writes a row only when what it
 * read changed, so a steady server writes nothing. A linked master keeps a record of these rows.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class HostDriveModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("server_drive");
    /** The drive model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<HostDriveModel> REF = ModelRef.of(HostDriveModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();
    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").build());

    /** What the drive is known by, unique per server: its serial, else {@code wwn:<wwn>}, else its kernel name. */
    public static final StringField IDENTITY = SCHEMA.addField(StringField.builder().name("identity").build());

    public static final StringField SERIAL = SCHEMA.addField(StringField.builder().name("serial").nullable(true)
        .build());

    public static final StringField WWN = SCHEMA.addField(StringField.builder().name("wwn").nullable(true).build());

    public static final StringField DRIVE_MODEL = SCHEMA.addField(StringField.builder().name("model").nullable(true)
        .build());

    public static final LongField SIZE_BYTES = SCHEMA.addField(LongField.builder().name("size_bytes")
        .byteSize(ByteUnit.BYTE).build());

    public static final IntegerField LOGICAL_SECTOR = SCHEMA.addField(
        IntegerField.builder().name("logical_sector").build());

    public static final IntegerField PHYSICAL_SECTOR = SCHEMA.addField(
        IntegerField.builder().name("physical_sector").build());

    /** Whether it spins; null when the kernel did not say. */
    public static final BooleanField ROTATIONAL = SCHEMA.addField(BooleanField.builder("rotational").build());

    /** Where the kernel put it at the last read ({@code sda}): a place, never its name. */
    public static final StringField NODE = SCHEMA.addField(StringField.builder().name("node").nullable(true).build());

    /** The enclosure slot it was last seen in, where the hardware has one. */
    public static final StringField BAY_SLOT = SCHEMA.addField(StringField.builder().name("bay_slot").nullable(true)
        .build());

    /** Its {@code /dev/disk/by-path} name at the last read: the controller port it was last seen on. */
    public static final StringField BAY_PATH = SCHEMA.addField(StringField.builder().name("bay_path").nullable(true)
        .build());

    /** What it holds, as the sweep read it: a JSON list of {@code HostDrives.Holding}, empty for an empty drive. */
    public static final TextField HOLDS = SCHEMA.addField(TextField.builder().name("holds").nullable(true).build());

    /** When a sweep that read the drives first no longer listed it, null while it is there. */
    public static final DateTimeField MISSING_SINCE = SCHEMA.addField(
        DateTimeField.builder().name("missing_since").build());

    /** When Hohenheim last started its short self-test, null for never. */
    public static final DateTimeField SHORT_TEST_AT = SCHEMA.addField(
        DateTimeField.builder().name("short_test_at").build());

    /** When Hohenheim last started its long self-test, null for never. */
    public static final DateTimeField LONG_TEST_AT = SCHEMA.addField(
        DateTimeField.builder().name("long_test_at").build());

    /**
     * Whether root allowed a disk pool to erase it at install ({@code install-host.sh --pool-drive} or
     * {@code --pool-controller}), as the inventory read it from the helper; null when the inventory did not say.
     */
    public static final BooleanField POOL_ALLOWED = SCHEMA.addField(BooleanField.builder("pool_allowed").build());

    /** The disk pool it belongs to, null for none. */
    public static final IntegerField POOL_ID = SCHEMA.addField(IntegerField.builder().name("pool_id").build());

    /** Its role in that pool ({@code DiskPools.Role}'s token), null for none. */
    public static final StringField POOL_ROLE = SCHEMA.addField(StringField.builder().name("pool_role")
        .nullable(true).build());


    /**
     * When an operator took it out of use, null while it is in use: Hohenheim stops its motor and never wakes it again
     * (DrivesOutOfUse), and its leaving raises no alert.
     */
    public static final DateTimeField OUT_OF_USE_SINCE = SCHEMA.addField(
        DateTimeField.builder().name("out_of_use_since").build());

    /** Since when Hohenheim last found it stopped or stopped it, while out of use; null for not known stopped. */
    public static final DateTimeField STOPPED_AT = SCHEMA.addField(DateTimeField.builder().name("stopped_at").build());

    /** How often it was found spinning and stopped again while out of use; null for never. */
    public static final IntegerField WOKEN_COUNT = SCHEMA.addField(IntegerField.builder().name("woken_count").build());

    /** When it was last found spinning while out of use, null for never. */
    public static final DateTimeField WOKEN_AT = SCHEMA.addField(DateTimeField.builder().name("woken_at").build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** What the sweep reads is bookkeeping no change captures. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    /** @return one server's drives, every one it ever saw, in the order they were first seen */
    public @NonNull List<Row> findByServerId(int serverId) {
        return find().where(SERVER_ID.eq(serverId)).orderBy(ID, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("drive", "drives", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("schijf", "schijven", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "HostDrive"; }

    @Override
    public String getTableName() { return "server_drives"; }

    @Override
    public Schema getSchema() { return SCHEMA; }
}
