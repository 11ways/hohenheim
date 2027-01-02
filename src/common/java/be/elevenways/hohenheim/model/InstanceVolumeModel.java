package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.OptimisticLockingBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One Hohenheim-owned host directory mounted into an instance -- THE volume mechanism,
 * replacing Docker named volumes for every tier.
 *
 * AIDEV-NOTE: {@link #HOST_PATH} is DERIVED ({@code <data_path>/volumes/<instance>/<name>})
 * and stored anyway, deliberately. It is evidence: an operator reading the row must see the
 * directory a reclaim would delete without re-running the derivation in their head, and a
 * changed data_path setting must be visible as a MISMATCH rather than silently re-pointing
 * every mount. Nothing reads it as the authority -- the deploy path re-derives.
 *
 * AIDEV-NOTE: names and container paths are OPERATOR IDENTIFIERS and are never localized;
 * only the field labels and refusals are microcopy.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public class InstanceVolumeModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_volume");
    /** The instance volume model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceVolumeModel> REF = ModelRef.of(InstanceVolumeModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a volume is named by in an assistant's tools: "VO12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "VO"));

    static {
        AssistantNoun.declare(MODEL_ID, InstanceVolumeModel.class, "volume");
    }

    /** The volume every workspace carries: its {@code /home/site} data directory. */
    public static final String HOME_VOLUME = "home";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the volume belongs to, which an assistant names by its code ({@code list kind=volume of=AP12}). */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());

    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_name"))
        .help(HohenheimMicrocopy.HELP.of("volume_name"))
        .build());

    public static final StringField CONTAINER_PATH = SCHEMA.addField(
        StringField.builder().name("container_path")
            .required()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_path"))
            .help(HohenheimMicrocopy.HELP.of("container_path"))
            .build());

    /** Enforced size cap; null = no cap (only legal on a backend that cannot enforce one). */
    public static final LongField QUOTA_BYTES = SCHEMA.addField(
        LongField.builder().name("quota_bytes")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("quota_bytes"))
            .help(HohenheimMicrocopy.HELP.of("quota_bytes"))
            .byteSize(ByteUnit.BYTE)
            .absent(HohenheimMicrocopy.INSTANCE_VOLUME.of("no_quota"))
            .build());

    /** A volume no two releases may hold at once: its instance stops before the next starts. */
    public static final BooleanField EXCLUSIVE = SCHEMA.addField(
        BooleanField.builder("exclusive").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("exclusive_volume"))
            .help(HohenheimMicrocopy.HELP.of("exclusive_volume"))
            .build());

    /** Whether the volume's files are overwritten in place, no copy-on-write: what a database's files want. */
    public static final BooleanField IN_PLACE = SCHEMA.addField(inPlaceField());

    /**
     * Whether Hohenheim alone writes the folder (a KDC's database): its files are read in the file manager and over
     * SFTP but never changed there, only by the app and the acts that own it.
     */
    public static final BooleanField MANAGED = SCHEMA.addField(managedField());

    /** THE declaration of the written-by-Hohenheim-alone fact, a volume's and a template volume's field alike. */
    public static @NonNull BooleanField managedField() {
        return BooleanField.builder("managed").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_managed"))
            .help(HohenheimMicrocopy.HELP.of("volume_managed"))
            .build();
    }

    /**
     * The user number the folder itself is given to, as the app's image runs its program (a linuxserver.io image's
     * PUID); null leaves it as made: root's, or the image's own user's where that is not root.
     *
     * AIDEV-NOTE: the top folder only, never what it holds, applied when the folder is made, when the owner changes and
     * after a first use laid the image's own directory there. Hohenheim never guesses it from the image: PUID is an
     * image convention, not ours.
     */
    public static final IntegerField OWNER_UID = SCHEMA.addField(IntegerField.builder().name("owner_uid")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_owner_uid"))
        .help(HohenheimMicrocopy.HELP.of("volume_owner_uid")).build());

    /** The group number the folder itself is given to beside {@link #OWNER_UID}; null for the user's own number. */
    public static final IntegerField OWNER_GID = SCHEMA.addField(IntegerField.builder().name("owner_gid")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_owner_gid"))
        .help(HohenheimMicrocopy.HELP.of("volume_owner_gid")).build());

    /**
     * Whether Hohenheim keeps the folder's files: false for a folder of disposable writes (a transcode, an unfinished
     * download, a cache), which is in no release snapshot, no app snapshot and no backup, and which a roll back or a
     * restore leaves holding what it holds; a backup, a move or a copy carries its declaration and none of its files.
     *
     * AIDEV-NOTE: said when the folder is made; from not kept to kept takes nothing away, and from kept to not kept
     * ends the backups of files an operator was promised are kept, so it asks the operator's confirmation, which is
     * told that the copies taken before keep their files (InstanceVolumes.declareOnHost, SM2 2026-12-18).
     * Every act that keeps a folder's files asks InstanceVolumes.kept, never this column.
     */
    public static final BooleanField KEPT = SCHEMA.addField(BooleanField.builder("kept").defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_kept"))
        .help(HohenheimMicrocopy.HELP.of("volume_kept"))
        .build());

    /**
     * Whether the folder's files never change once written (photos, uploads named by their digest). Such a folder needs
     * no instant snapshot: a backup sends its new files alone, beside the app's archive which names them, and no release
     * copy, app snapshot or roll back holds or changes it.
     */
    public static final BooleanField WRITE_ONCE = SCHEMA.addField(writeOnceField());

    /**
     * The folders inside a volume whose files never change that its backups leave empty (an upload's unfinished files),
     * each by its path there; such a folder comes back empty.
     */
    public static final ListField<String> LEFT_OUT = SCHEMA.addField(leftOutField());

    /**
     * The folders inside a volume whose files never change that hold files which do (pictures made again), each by its
     * path there: backed up as they are at each backup, and nobody is told when one changed or went.
     */
    public static final ListField<String> CHANGING = SCHEMA.addField(changingField());

    /**
     * Whether the app of a volume whose files never change deletes files of its own there: it never writes one again
     * but lets go of those it needs no longer. One that went is then counted on the backup and nobody is alerted,
     * unless very much went at once; one that changed is told as ever.
     */
    public static final BooleanField APP_DELETES = SCHEMA.addField(appDeletesField());

    /**
     * When the folder this volume was split off was emptied for good (FolderSplits.keep); null for a volume that was not
     * split off, that waits for a person's word, or that was kept before this was written down.
     */
    public static final DateTimeField SPLIT_KEPT_AT = SCHEMA.addField(
        DateTimeField.builder().name("split_kept_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("split_kept_at"))
            .build());

    /** THE declaration of the folders left out of a backup, a volume's and a template volume's field alike. */
    public static @NonNull ListField<String> leftOutField() {
        return ListField.builder(StringField.builder().name("folder").build()).name("left_out")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_left_out"))
            .help(HohenheimMicrocopy.HELP.of("volume_left_out")).build();
    }

    /** THE declaration of the folders whose files do change, a volume's and a template volume's field alike. */
    public static @NonNull ListField<String> changingField() {
        return ListField.builder(StringField.builder().name("folder").build()).name("changing")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_changing"))
            .help(HohenheimMicrocopy.HELP.of("volume_changing")).build();
    }

    /** THE declaration of an app that deletes files of its own, a volume's and a template volume's field alike. */
    public static @NonNull BooleanField appDeletesField() {
        return BooleanField.builder("app_deletes").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_app_deletes"))
            .help(HohenheimMicrocopy.HELP.of("volume_app_deletes"))
            .build();
    }

    /** THE declaration of the never-change-once-written fact, a volume's and a template volume's field alike. */
    public static @NonNull BooleanField writeOnceField() {
        return BooleanField.builder("write_once").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_write_once"))
            .help(HohenheimMicrocopy.HELP.of("volume_write_once"))
            .build();
    }

    /**
     * THE declaration of the overwritten-in-place fact, a volume's and a template volume's field alike.
     *
     * AIDEV-NOTE: fixed once the folder is made: the filesystem applies it to files made after it, so a folder that
     * holds files cannot change it (VolumeDeclarationOperations refuses, saying to make a new volume and copy).
     */
    public static @NonNull BooleanField inPlaceField() {
        return BooleanField.builder("in_place").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volume_in_place"))
            .help(HohenheimMicrocopy.HELP.of("volume_in_place"))
            .build();
    }

    public static final StringField HOST_PATH = SCHEMA.addField(
        StringField.builder().name("host_path")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("host_path"))
            .build());

    /**
     * The storage area the folder lives on ({@code storage_areas}); null for the server's FIRST area, its volume root,
     * where every folder made before areas existed lives. Changed only by the move (FolderAreaMoves), which carries
     * the folder's files with it.
     */
    public static final IntegerField AREA_ID = SCHEMA.addField(
        IntegerField.builder().name("area_id").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area")).build());

    /**
     * The drive the folder stands on whole, where {@link #AREA_ID} is a pool of drives as they are and its owner's
     * kind asks one drive ({@code disk_pool_members}); null for a folder on the area itself.
     */
    public static final IntegerField POOL_MEMBER_ID = SCHEMA.addField(
        IntegerField.builder().name("pool_member_id").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("pool_drive"))
            .build());

    public static final LongField USED_BYTES = SCHEMA.addField(
        LongField.builder().name("used_bytes").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("used_bytes"))
            .absent(HohenheimMicrocopy.INSTANCE_VOLUME.of("never_measured")).byteSize(ByteUnit.BYTE).build());

    public static final DateTimeField OBSERVED_AT = SCHEMA.addField(
        DateTimeField.builder().name("observed_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("observed_at"))
            .absent(HohenheimMicrocopy.INSTANCE_VOLUME.of("never_measured")).build());

    /**
     * When the folder's first use was settled, once: given what the app's image ships at its path, found holding its
     * owner's files at its first mounting deploy, or given the files a move or a restore carried; null until then,
     * whoever made the row.
     *
     * AIDEV-NOTE: a recorded fact, never inferred from "the folder was made just now": a folder made by volume_set
     * before any deploy is filled by that deploy, and one emptied on purpose after its first use stays empty, whether
     * the image or its owner gave it its files. A move or a restore lays the carried files in and stamps it, so nothing
     * of the image lands under them.
     */
    public static final DateTimeField FILLED_AT = SCHEMA.addField(
        DateTimeField.builder().name("filled_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("filled_at"))
            .absent(HohenheimMicrocopy.INSTANCE_VOLUME.of("never_filled")).build());

    /**
     * When a fill from the image began writing into the folder, recorded before its first byte; null again once that
     * fill completed ({@link #FILLED_AT}) or its leftovers were emptied. Set with {@link #FILLED_AT} null, the folder
     * holds a fill that was cut off: the next deploy empties it and fills it again.
     */
    public static final DateTimeField FILL_BEGAN_AT = SCHEMA.addField(
        DateTimeField.builder().name("fill_began_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("fill_began_at"))
            .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    /** Usage observations and the fill facts are bookkeeping; only declaration edits move the reviewed version. */
    public static final OptimisticLockingBehaviour LOCKING = SCHEMA.addBehaviour(
        OptimisticLockingBehaviour.create().outsideVersion(USED_BYTES, OBSERVED_AT, FILLED_AT, FILL_BEGAN_AT,
            SPLIT_KEPT_AT));
    public static final IntegerField VERSION = LOCKING.versionField();

    /** @return this instance's volumes, name-ordered */
    public List<Row> findByInstanceId(int instanceId) {
        return find().where(INSTANCE_ID.eq(instanceId)).orderBy(NAME, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app volume", "app volumes", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-volume", "app-volumes", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "InstanceVolume"; }

    @Override
    public String getTableName() { return "instance_volumes"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /**
     * A volume's change is filed on its instance. Its measured use is a fact the disk sweep reads, no change.
     *
     * AIDEV-NOTE: a set-based update records a change per row for every captured field it assigns (ChangeWriter),
     * so a field the sweep writes every ten minutes must be excepted here or each folder makes a history line.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(USED_BYTES, OBSERVED_AT, SPLIT_KEPT_AT).filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));
}
