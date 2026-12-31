package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * One line somebody pastes on a computer to connect it to its place: once, within the hour, and what came of it.
 *
 * AIDEV-NOTE: the code is kept, encrypted, for as long as it opens something, as its page shows it again after a
 * reload; whoever opened the line got a claim instead, of which only the hash is kept.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class BackupConnectLinkModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_connect_link");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the place is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").required().build());

    /** What the line ends with; null once it was opened. */
    public static final StringField CODE = SCHEMA.addField(
        StringField.builder().name("code").secret().encrypted().nullable(true).build());

    public static final StringField CODE_HASH = SCHEMA.addField(
        StringField.builder().name("code_hash").required().build());

    /** The hash of what the opened script hands its key over with; null before it was opened and once it did. */
    public static final StringField CLAIM_HASH = SCHEMA.addField(
        StringField.builder().name("claim_hash").nullable(true).build());

    /** Whose key the computer's becomes. */
    public static final UuidField MADE_BY = SCHEMA.addField(UuidField.builder().name("made_by").required().build());

    public static final DateTimeField MADE_AT = SCHEMA.addField(
        DateTimeField.builder().name("made_at").required().build());

    public static final DateTimeField EXPIRES_AT = SCHEMA.addField(
        DateTimeField.builder().name("expires_at").required().build());

    public static final DateTimeField OPENED_AT = SCHEMA.addField(
        DateTimeField.builder().name("opened_at").nullable(true).build());

    public static final StringField OPENED_FROM = SCHEMA.addField(
        StringField.builder().name("opened_from").nullable(true).build());

    /** When its computer handed its key over. */
    public static final DateTimeField KEY_AT = SCHEMA.addField(
        DateTimeField.builder().name("key_at").nullable(true).build());

    /** When its computer said that somebody saved the passphrase. */
    public static final DateTimeField SAVED_AT = SCHEMA.addField(
        DateTimeField.builder().name("saved_at").nullable(true).build());

    /** Whether whoever opens it only gets files back, its key ending by itself, or becomes the place's computer. */
    public static final BooleanField ONLY_FILES = SCHEMA.addField(
        BooleanField.builder().name("only_files").defaultValue(false).build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("connect line", "connect lines", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("verbindingsregel", "verbindingsregels", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupConnectLink"; }
    @Override public String getTableName() { return "backup_connect_links"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public @NonNull List<Field<?, ?>> getChangeKeyFields() { return List.of(INSTANCE_ID); }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
