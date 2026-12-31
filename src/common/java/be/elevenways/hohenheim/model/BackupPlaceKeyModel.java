package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Each key a place ever had, by its fingerprint alone.
 *
 * AIDEV-NOTE: zenit-auth deletes the keys of a deleted account, and then knows nothing of them. This keeps enough to
 * answer such a computer that its key was ended, instead of counting it as a stranger's failed sign-in.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class BackupPlaceKeyModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_place_key");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the place is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").required().build());

    public static final StringField FINGERPRINT = SCHEMA.addField(
        StringField.builder().name("fingerprint").required().build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").required().build());

    /** Until when a key opens the place to get files back alone, beside its computer's own; null for that one. */
    public static final DateTimeField FILES_UNTIL = SCHEMA.addField(
        DateTimeField.builder().name("files_until").nullable(true).build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("key of a place for backups", "keys of places for backups", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sleutel van een plaats voor back-ups", "sleutels van plaatsen voor back-ups", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupPlaceKey"; }
    @Override public String getTableName() { return "backup_place_keys"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
