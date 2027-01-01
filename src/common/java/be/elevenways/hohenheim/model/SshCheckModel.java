package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * One look of a model at a stretch of what was started after an SSH sign-in (server SshChecks writes them). It keeps what
 * the model found also once a person called it fine, so that the two can be compared.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshCheckModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_check");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshCheckModel> REF = ModelRef.of(SshCheckModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** The linked server the sign-in was on; null for this one. */
    public static final UuidField SERVER_ID = SCHEMA.addField(UuidField.builder().name("server_id").build());

    public static final UuidField SIGN_IN_ID = SCHEMA.addField(UuidField.builder().name("sign_in_id").build());

    /** The first and the last line of the stretch. */
    public static final DateTimeField FIRST_AT = SCHEMA.addField(DateTimeField.builder().name("first_at").build());
    public static final DateTimeField LAST_AT = SCHEMA.addField(DateTimeField.builder().name("last_at").build());

    /** How many lines the model was given, and how many were usual and left out. */
    public static final IntegerField SENT = SCHEMA.addField(IntegerField.builder().name("sent").build());
    public static final IntegerField USUAL = SCHEMA.addField(IntegerField.builder().name("usual").build());

    /** What came of it ({@link be.elevenways.hohenheim.SshFound}). */
    public static final StringField FOUND = SCHEMA.addField(StringField.builder().name("found").build());

    /** What kind of thing the model saw (server SshWorkKinds); null for none. */
    public static final StringField KIND = SCHEMA.addField(StringField.builder().name("kind").build());

    /** How sure the model was that somebody should be told, in percent; null where it was not asked or did not say. */
    public static final IntegerField SURE = SCHEMA.addField(IntegerField.builder().name("sure").build());

    /** Why nothing is known, or which rule made it graver than the model said; null for neither. */
    public static final StringField WHY = SCHEMA.addField(StringField.builder().name("why").build());

    public static final StringField MODEL = SCHEMA.addField(StringField.builder().name("model").build());

    public static final DateTimeField CHECKED_AT = SCHEMA.addField(DateTimeField.builder().name("checked_at").build());

    /** When a person said that it was fine after all; null for not. */
    public static final DateTimeField SAID_FINE_AT = SCHEMA.addField(DateTimeField.builder().name("said_fine_at").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("SSH check", "SSH checks", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("SSH-controle", "SSH-controles", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshCheck"; }

    @Override
    public String getTableName() { return "ssh_checks"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The check's own rows, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
