package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.i18n.PlantedNames;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One storage area of a server: an existing mount point whose kind the probe detected, where folders may live, under
 * a name every screen calls it by. THE home of a server's storage: its first area ({@link #VOLUME_ROOT}, the volume
 * root the helper is installed with) is a row like every other.
 *
 * AIDEV-NOTE: the server row's volume columns ({@code volume_backend}, {@code volume_root}, ...) were M018's source and
 * are dropped by it; the probe stores its finding here (VolumeBackends.store). The kind is DETECTED at registration and
 * by every check, never chosen (VolumeBackend's note). A linked master keeps a record of a server's areas: a person
 * registers them, and the master's page of a server and its folders' area ids read them there.
 *
 * AIDEV-NOTE: the first area is made with its server (HostModel's create hook; M018 for every server before areas,
 * M020 for a server an offline command stored before that hook lived in the model), never by a read. It is PLANTED:
 * no typed name and the key {@link #FIRST}, so every reader reads its default name in their own language until an
 * operator renames it (PlantedNames); every other area carries the name it was registered under. Its root stays empty
 * until its first probe stores the evidence of the volume root setting.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class StorageAreaModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("storage_area");
    /** The storage area model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<StorageAreaModel> REF = ModelRef.of(StorageAreaModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();
    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));


    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final IntegerField HOST_ID = SCHEMA.addField(
        IntegerField.builder().name("host_id").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("server")).build());

    /**
     * The mount point, a plain absolute path; its folders live at {@code <root>/<instance>/<name>}. Empty only on a
     * first area never probed: its root is the volume root setting (StorageAreas).
     */
    public static final StringField ROOT = SCHEMA.addField(StringField.builder().name("root").nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_root")).build());

    /** The name a person gave the area, unique per server; null on a first area still called by its default. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_name")).build());

    /** The planted default name's key ({@link #FIRST}), null on an area registered under a name. */
    public static final StringField PLANTING_KEY = SCHEMA.addField(
        StringField.builder().name("planting_key").nullable(true).build());

    /** The planting of the areas' default names, by {@link #PLANTING_KEY}. */
    public static final PlantedNames.Planting PLANTING = PlantedNames.planting("storage_areas.planting_key");

    /** The key of a server's first area's default name. */
    public static final String FIRST = PLANTING.declare("first", HohenheimIds.id("storage_area_first"),
        StorageAreaModel.class, HohenheimMicrocopy.STORAGE_AREA.of("first_area_name"));

    /** The longest name an area may carry. */
    public static final int NAME_MAX = 64;

    public static final EnumField KIND = SCHEMA.addField(VolumeBackendRegistry.fieldBuilder("kind")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_backend")).build());

    /** What the probe read, so a kind's verdict names its own reason. */
    public static final TextField KIND_DETAIL = SCHEMA.addField(
        TextField.builder().name("kind_detail").nullable(true).build());

    public static final LongField SIZE_BYTES = SCHEMA.addField(LongField.builder().name("size_bytes")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_size")).byteSize(ByteUnit.BYTE).build());

    public static final LongField FREE_BYTES = SCHEMA.addField(LongField.builder().name("free_bytes")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_free")).byteSize(ByteUnit.BYTE).build());

    /** Whether this is the server's first area, its volume root: one per server, never given up. */
    public static final BooleanField VOLUME_ROOT = SCHEMA.addField(
        BooleanField.builder("volume_root").defaultValue(false).build());

    public static final DateTimeField PROBED_AT = SCHEMA.addField(
        DateTimeField.builder().name("probed_at").build());

    /**
     * What the area's data is known by: the file system its folders were made on and where it is mounted; null until
     * they were seen in one (AreaData).
     */
    public static final StringField DATA_IDENTITY = SCHEMA.addField(
        StringField.builder().name("data_identity").nullable(true).build());

    /** Since when an app waits for the area's data; null while none does. */
    public static final DateTimeField AWAY_SINCE = SCHEMA.addField(
        DateTimeField.builder().name("away_since").nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    /**
     * What people do to an area (register it, give it up) is captured; what each check finds there (its kind, its
     * evidence, its room) is bookkeeping no change captures.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(KIND, KIND_DETAIL, SIZE_BYTES, FREE_BYTES, PROBED_AT, DATA_IDENTITY, AWAY_SINCE));

    /** @return the area's name: the typed one, else its planted default in the reader's language */
    public static @NonNull Microcopy nameOf(@NonNull Row area) {
        return PLANTING.name(area.get(NAME), area.get(PLANTING_KEY));
    }

    /** @return one server's areas, its first one first, then in the order they were registered */
    public @NonNull List<Row> findByHostId(int hostId) {
        return find().where(HOST_ID.eq(hostId)).orderBy(VOLUME_ROOT, SortOrder.DESC).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the server's first area, its volume root; null before its first probe or need made it */
    public @Nullable Row firstOf(int hostId) {
        return find().where(HOST_ID.eq(hostId)).where(VOLUME_ROOT.eq(true)).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("storage area", "storage areas", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("opslaggebied", "opslaggebieden", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "StorageArea"; }

    @Override
    public String getTableName() { return "storage_areas"; }

    @Override
    public Schema getSchema() { return SCHEMA; }
}
