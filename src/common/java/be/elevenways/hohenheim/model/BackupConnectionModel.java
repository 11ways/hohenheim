package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One connection of a computer that backs up here, as Hohenheim saw it: when, from where, what arrived.
 *
 * AIDEV-NOTE: what could not be measured stays null, never zero, and Borg's own exit code says only that its side ended
 * well. What was served is what Borg closed; whether the computer backed up all it meant to is the computer's to say.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class BackupConnectionModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_connection");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the place is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").required().build());

    /** What came of it ({@link Outcome}). */
    public static final StringField OUTCOME = SCHEMA.addField(
        StringField.builder().name("outcome").required().build());

    /** The address it came from; null when the connection told none. */
    public static final StringField ADDRESS = SCHEMA.addField(
        StringField.builder().name("address").nullable(true).build());

    public static final DateTimeField BEGAN_AT = SCHEMA.addField(
        DateTimeField.builder().name("began_at").required().build());

    public static final DateTimeField ENDED_AT = SCHEMA.addField(
        DateTimeField.builder().name("ended_at").required().build());

    /** Borg's exit code; null when none was heard. */
    public static final IntegerField EXIT_CODE = SCHEMA.addField(
        IntegerField.builder().name("exit_code").nullable(true).build());

    /** What the place held when it ended. */
    public static final LongField HELD_BYTES = SCHEMA.addField(
        LongField.builder().name("held_bytes").nullable(true).build());

    /** What this connection added; null when what was there before, or after, is not known. */
    public static final LongField ADDED_BYTES = SCHEMA.addField(
        LongField.builder().name("added_bytes").nullable(true).build());

    /** What the computer said became of the backup ({@link Told}); null while it said nothing. */
    public static final StringField TOLD = SCHEMA.addField(
        StringField.builder().name("told").nullable(true).build());

    /** How many files it said the backup holds; null when it did not say. */
    public static final LongField TOLD_FILES = SCHEMA.addField(
        LongField.builder().name("told_files").nullable(true).build());

    /** How many old backups it said it removed after this one; null when it did not say. */
    public static final IntegerField TOLD_REMOVED = SCHEMA.addField(
        IntegerField.builder().name("told_removed").nullable(true).build());

    /** What a computer says became of its backup. */
    public enum Told {

        FINISHED,

        /** Made, but some of the files could not be read. */
        UNREAD,

        FAILED;

        public @NonNull String token() {
            return BlastString.lower(this.name());
        }

        /** @return the one with this token, null for none */
        public static @Nullable Told ofToken(@Nullable String token) {
            return BlastCollection.first(values(), each -> each.token().equals(token));
        }
    }

    /** What came of a connection. */
    public enum Outcome {

        /** Borg answered it, and what the computer wrote was closed by Borg itself, or could not be read. */
        SERVED("served"),

        /** Borg answered it and the place is as it was: a list, a check of the computer's, its first beginning. */
        LOOKED("looked"),

        /** Borg answered it, and what the computer sent was never finished: it was gone, killed or cut short. */
        CUT_OFF("cut_off"),

        /** It was turned away in words, the place unchanged. */
        REFUSED("refused"),

        /** Its key was ended, or the account the key belongs to is closed. */
        KEY_ENDED("key_ended"),

        /** Nothing arrived: the computer alone told of a backup, one that failed before it came here or never did. */
        UNSEEN("unseen");

        private final String token;

        Outcome(@NonNull String token) {
            this.token = token;
        }

        public @NonNull String token() {
            return this.token;
        }
    }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("backup connection", "backup connections", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("back-upverbinding", "back-upverbindingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupConnection"; }
    @Override public String getTableName() { return "backup_connections"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public @NonNull List<Field<?, ?>> getChangeKeyFields() { return List.of(INSTANCE_ID); }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
