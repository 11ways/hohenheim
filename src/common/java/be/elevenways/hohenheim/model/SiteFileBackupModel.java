package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One backup of a static address's own files: which address, the storage it went to, and the list that names every file
 * of it (FileSets). Only the files no earlier list held were sent, so a backup's size is not what it added.
 *
 * AIDEV-NOTE: a backup outlives its address, as an app's outlives its app: no foreign key to it, and it restores into
 * another address then.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SiteFileBackupModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("site_file_backup");

    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SiteFileBackupModel> REF = ModelRef.of(SiteFileBackupModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a backup of files is named by in an assistant's tools: "FB12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "FB"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The address whose files these are, which an assistant names by its code ({@code of=S12}). */
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("site"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(SiteModel.MODEL_ID)))
        .build());

    /** The address's name when the backup was taken. */
    public static final StringField SITE_NAME = SCHEMA.addField(StringField.builder().name("site_name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name")).build());

    public static final IntegerField TARGET_ID = SCHEMA.addField(IntegerField.builder().name("target_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("backup_target")).build());

    public static final EnumField STATUS = SCHEMA.addField(BackupStatus.field());

    /** The key of the backup's list on the storage. */
    public static final StringField REMOTE_KEY = SCHEMA.addField(StringField.builder().name("remote_key")
        .filterable(false).label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("remote_key")).build());

    /** The checksum of the stored list, as read back from the storage. */
    public static final StringField SHA256 = SCHEMA.addField(StringField.builder().name("sha256").filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sha256")).build());

    /** What the files of the backup hold together. */
    public static final LongField SIZE_BYTES = SCHEMA.addField(LongField.builder("size_bytes").filterable(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("size_bytes")).byteSize(ByteUnit.BYTE).build());

    /** How many files the backup holds. */
    public static final IntegerField FILES = SCHEMA.addField(IntegerField.builder().name("files").filterable(false)
        .label(HohenheimMicrocopy.SITE.of("backup_files")).build());

    /** What the files hold that were new, and so sent. */
    public static final LongField SENT_BYTES = SCHEMA.addField(LongField.builder("sent_bytes").filterable(false)
        .label(HohenheimMicrocopy.SITE.of("backup_sent_bytes")).byteSize(ByteUnit.BYTE).build());

    public static final TextField ERROR = SCHEMA.addField(TextField.builder().name("error").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** As {@link InstanceBackupModel#FOUND_AT}. */
    public static final DateTimeField FOUND_AT = SCHEMA.addField(DateTimeField.builder().name("found_at").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("file backup", "file backups", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("bestandsback-up", "bestandsback-ups", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SiteFileBackup"; }
    @Override public String getTableName() { return "site_file_backups"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /** Whether this backup can be restored: complete, and naming its committed key. */
    public static boolean isRestorable(@NonNull Row backup) {
        return BackupStatus.restorable(backup.get(STATUS), backup.get(REMOTE_KEY));
    }

    /** Whether no sending of this backup runs any more, so a person may delete it; a status nobody knows is not. */
    public static boolean isSettled(@NonNull Row backup) {
        BackupStatus status = BackupStatus.parse(backup.get(STATUS));
        return status != null && status.settled();
    }

    /** The ledger is the system's own bookkeeping; the restore and delete operations write the activity rows. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
