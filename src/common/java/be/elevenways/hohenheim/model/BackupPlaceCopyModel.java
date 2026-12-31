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
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * One instant copy of a place one computer backs up into, taken before Hohenheim made room in it: what the place can be
 * put back to for as long as the copy is kept (ComputerCare).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class BackupPlaceCopyModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_place_copy");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the place is. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id").required().build());

    public static final DateTimeField TAKEN_AT = SCHEMA.addField(
        DateTimeField.builder().name("taken_at").required().build());

    /** What the place held when it was taken; null when that could not be read. */
    public static final LongField HELD_BYTES = SCHEMA.addField(
        LongField.builder().name("held_bytes").nullable(true).build());

    /** What Hohenheim freed in the place right after it, which this copy still holds; null when not known. */
    public static final LongField FREED_BYTES = SCHEMA.addField(
        LongField.builder().name("freed_bytes").nullable(true).build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("copy of a place for backups", "copies of places for backups", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("kopie van een plaats voor back-ups", "kopieën van plaatsen voor back-ups",
            Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupPlaceCopy"; }
    @Override public String getTableName() { return "backup_place_copies"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
