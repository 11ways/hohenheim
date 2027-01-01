package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.SshFound;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Somebody who signed in over SSH, here or on a server whose recording is kept here (SshRecords writes them).
 *
 * AIDEV-NOTE: {@link #SEQ} rises with every change of a row of this table or of {@link SshProgramModel}, one count for
 * both: a keeper says up to which it has, and gets every row above it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshSignInModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_sign_in");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshSignInModel> REF = ModelRef.of(SshSignInModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** What an assistant names one by ("SI12"), given as it is first shown one. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SI").givenWhenShown());

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** The linked server it happened on; null for this one. */
    public static final UuidField SERVER_ID = SCHEMA.addField(UuidField.builder().name("server_id").build());

    /** The last change of the row, in the count of the server it happened on. */
    public static final LongField SEQ = SCHEMA.addField(LongField.builder().name("seq").build());

    public static final StringField ACCOUNT = SCHEMA.addField(StringField.builder().name("account")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_account")).build());

    /** What opened it: a key's fingerprint, else sshd's own word such as "password"; empty where that is not known. */
    public static final StringField WAY = SCHEMA.addField(StringField.builder().name("way")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_way")).build());

    /** What the key was called when it was used: the name somebody gave it, else its own comment. */
    public static final StringField KEY_NAME = SCHEMA.addField(StringField.builder().name("key_name").build());

    /** Where it came from; empty where that is not known. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_from")).build());

    /** What of it was new then, comma separated: key, place, account. */
    public static final StringField NEWS = SCHEMA.addField(StringField.builder().name("news").build());

    /** The kernel's number for it with the machine's start in front; null while nothing is recorded of it. */
    public static final StringField SESSION = SCHEMA.addField(StringField.builder().name("session").build());

    /** The process of sshd that let it in, 0 for not known. */
    public static final LongField PROCESS = SCHEMA.addField(LongField.builder().name("process").build());

    /** Whether what it started is recorded. */
    public static final BooleanField RECORDED = SCHEMA.addField(BooleanField.builder().name("recorded").build());

    /** How often, for a key that may only run its one command: one row a day. */
    public static final IntegerField TIMES = SCHEMA.addField(IntegerField.builder().name("times").build());

    public static final DateTimeField SIGNED_IN_AT = SCHEMA.addField(DateTimeField.builder().name("signed_in_at")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_signed_in")).build());

    /** The last sign-in of the row or the last program of it. */
    public static final DateTimeField LAST_AT = SCHEMA.addField(DateTimeField.builder().name("last_at").build());

    public static final DateTimeField ENDED_AT = SCHEMA.addField(DateTimeField.builder().name("ended_at")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_ended")).build());

    /** How many programs were started. */
    public static final IntegerField STARTED = SCHEMA.addField(IntegerField.builder().name("started")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_started")).build());

    /** How often a watched file was written. */
    public static final IntegerField FILES = SCHEMA.addField(IntegerField.builder().name("files")
        .label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_files")).build());

    /** How many programs were counted without their text, over the most a sign-in keeps a day. */
    public static final IntegerField NOT_KEPT = SCHEMA.addField(IntegerField.builder().name("not_kept").build());

    /** Since when something of it waits for a look of a model (server SshChecks); null for nothing. */
    public static final DateTimeField UNCHECKED_SINCE = SCHEMA.addField(DateTimeField.builder().name("unchecked_since").build());

    /** The gravest of what the looks at it came to; null while there was none. */
    public static final EnumField FOUND = SCHEMA.addField(foundField());

    /** What kind of thing the gravest look saw (server SshWorkKinds); null for none. */
    public static final StringField FOUND_KIND = SCHEMA.addField(StringField.builder().name("found_kind").build());

    /** How sure the model was of the gravest look, in percent. */
    public static final IntegerField FOUND_SURE = SCHEMA.addField(IntegerField.builder().name("found_sure").build());

    /** When the administrators were told of it; null for not. */
    public static final DateTimeField FOUND_TOLD_AT = SCHEMA.addField(DateTimeField.builder().name("found_told_at").build());

    /** Who said that what was found is fine, and when; null again once something graver than fine is found after it. */
    public static final StringField SAID_FINE_BY = SCHEMA.addField(StringField.builder().name("said_fine_by").build());
    public static final DateTimeField SAID_FINE_AT = SCHEMA.addField(DateTimeField.builder().name("said_fine_at").build());

    private static @NonNull EnumField foundField() {
        EnumField.Builder builder = EnumField.builder("found");
        for (SshFound found : SshFound.values()) {
            builder.value(found.token(), value -> value.displayName(found.token()).label(found.label()));
        }
        return builder.label(HohenheimMicrocopy.SSH_SIGN_IN.of("ssh_check")).build();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("SSH sign-in", "SSH sign-ins", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("SSH-aanmelding", "SSH-aanmeldingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshSignIn"; }

    @Override
    public String getTableName() { return "ssh_sign_ins"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The recorder's own rows, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
