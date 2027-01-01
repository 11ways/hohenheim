package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * What was started after an SSH sign-in: a program with its arguments, or a watched file that was written. The same one
 * by the same account within a sign-in and a day is one row, with how often and when last.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshProgramModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_program");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshProgramModel> REF = ModelRef.of(SshProgramModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** What an assistant names one by ("SD12"), given as it is first shown one. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SD").givenWhenShown());

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** The linked server it happened on; null for this one. */
    public static final UuidField SERVER_ID = SCHEMA.addField(UuidField.builder().name("server_id").build());

    public static final UuidField SIGN_IN_ID = SCHEMA.addField(UuidField.builder().name("sign_in_id").build());

    /** See {@link SshSignInModel#SEQ}. */
    public static final LongField SEQ = SCHEMA.addField(LongField.builder().name("seq").build());

    /** What it says (server SshRecords.Kind). */
    public static final StringField KIND = SCHEMA.addField(StringField.builder().name("kind").build());

    /** The account it ran as. */
    public static final StringField RAN_AS = SCHEMA.addField(StringField.builder().name("ran_as")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_as")).build());

    /** The program with its arguments, secrets blanked; the path for a file. */
    public static final TextField COMMAND = SCHEMA.addField(TextField.builder().name("command")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_program")).build());

    /** What makes two of them the same. */
    public static final StringField DIGEST = SCHEMA.addField(StringField.builder().name("digest").build());

    public static final IntegerField TIMES = SCHEMA.addField(IntegerField.builder().name("times")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_times")).build());

    public static final DateTimeField FIRST_AT = SCHEMA.addField(DateTimeField.builder().name("first_at")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_at")).build());

    public static final DateTimeField LAST_AT = SCHEMA.addField(DateTimeField.builder().name("last_at")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_last")).build());

    /** What the look at it came to ({@link be.elevenways.hohenheim.SshFound}); null while there was none. */
    public static final StringField FOUND = SCHEMA.addField(StringField.builder().name("found").build());

    /** Whether what was found rests on this line. */
    public static final BooleanField POINTS = SCHEMA.addField(BooleanField.builder().name("points").defaultValue(false).build());

    /** What makes it the same program of the same key in another sign-in on the same server; null where that is not known. */
    public static final StringField SAME = SCHEMA.addField(StringField.builder().name("same").build());

    public static final BelongsTo<SshSignInModel> SIGN_IN = SCHEMA.addRelation(BelongsTo.to(SshSignInModel.class)
        .name("sign_in").localKey(SIGN_IN_ID).remoteKey(SshSignInModel.ID).build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("program", "programs", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("programma", "programma's", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshProgram"; }

    @Override
    public String getTableName() { return "ssh_programs"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The recorder's own rows, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
