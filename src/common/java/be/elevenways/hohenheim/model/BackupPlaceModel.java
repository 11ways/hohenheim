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
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * What Hohenheim itself found out about the place one computer backs up into (ComputerBackups), one row per place.
 *
 * AIDEV-NOTE: the Borg id is recorded ONCE, at the first connection that left one, and never changed: a folder that
 * holds another one, or none, is refused from then on, so a place that went missing is never begun again empty.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class BackupPlaceModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_place");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the place is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").required().build());

    /** The Borg id its folder must hold; null until the computer began it. */
    public static final StringField REPOSITORY_ID = SCHEMA.addField(
        StringField.builder().name("repository_id").nullable(true).build());

    /** What it held on disk after the last connection that could be measured; null while none was. */
    public static final LongField HELD_BYTES = SCHEMA.addField(
        LongField.builder().name("held_bytes").nullable(true).build());

    /**
     * When the last backup arrived; null while none did. Of a computer that tells what became of each ({@link #TELLS})
     * only one both sides call finished, of any other what Borg closed.
     */
    public static final DateTimeField LAST_BACKUP_AT = SCHEMA.addField(
        DateTimeField.builder().name("last_backup_at").nullable(true).build());

    /** Whether its computer was connected by the line of its page, so it tells what became of each backup. */
    public static final BooleanField TELLS = SCHEMA.addField(
        BooleanField.builder().name("tells").defaultValue(false).build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("place for backups", "places for backups", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("plaats voor back-ups", "plaatsen voor back-ups", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupPlace"; }
    @Override public String getTableName() { return "backup_places"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
