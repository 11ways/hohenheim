package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * The name of a linked server that was kept to chosen people when it was removed (ServerSight.removed): words stored
 * while it was linked still hold it, and nobody can be shown any more to be allowed to read it.
 *
 * AIDEV-NOTE: the name and NOTHING else, no list of whom it was kept to: it exists to withhold a name, and no surface
 * lists these rows.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class KeptServerNameModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("kept_server_name");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The name as its link had it. One row each. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required().build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("name of a removed server", "names of removed servers", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("naam van een verwijderde server", "namen van verwijderde servers",
            Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "KeptServerName"; }
    @Override public String getTableName() { return "kept_server_names"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
