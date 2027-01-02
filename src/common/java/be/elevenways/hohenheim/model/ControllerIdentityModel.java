package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * The single row naming THIS controller; read through
 * {@code be.elevenways.hohenheim.server.ControllerIdentity}, never directly.
 */
public class ControllerIdentityModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("controller_identity");
    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** Always 1: the unique index on it is what makes the table single-row. */
    public static final IntegerField SINGLETON =
        SCHEMA.addField(IntegerField.builder().name("singleton").build());

    /** The lowercase alphanumeric namespace token every daemon resource name carries. */
    public static final StringField TOKEN =
        SCHEMA.addField(StringField.builder().name("token").build());

    public static final DateTimeField CREATED_AT =
        SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT =
        SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /**
     * The private half of the key pair the next Borg storage is added with, made when first asked and taken by the
     * save that uses it, so its public half can be added at the repository's server before the storage exists.
     */
    public static final TextField NEXT_REPOSITORY_KEY = SCHEMA.addField(TextField.builder().name("next_repository_key")
        .nullable(true).secret().encrypted().build());

    /**
     * The passphrases Hohenheim made for Borg repositories it creates, a JSON object by repository address: each is
     * stored before its repository is created and taken by the save of a storage holding it.
     */
    public static final TextField NEXT_REPOSITORY_PASSPHRASES = SCHEMA.addField(TextField.builder()
        .name("next_repository_passphrases").nullable(true).secret().encrypted().build());

    /** This server's settings files as the newest recovery archive holds them, a JSON object by path (KeptSettings). */
    public static final TextField KEPT_SETTINGS = SCHEMA.addField(TextField.builder().name("kept_settings")
        .nullable(true).secret().encrypted().build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("controller identity", "controller identities", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("controlleridentiteit", "controlleridentiteiten", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "ControllerIdentity"; }

    @Override
    public String getTableName() { return "controller_identity"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Plumbing: recorded, kept out of people's feeds. */
    public static final HistoryBehaviour HISTORY =
        SCHEMA.addBehaviour(HistoryBehaviour.optional().changes().internal());
}
