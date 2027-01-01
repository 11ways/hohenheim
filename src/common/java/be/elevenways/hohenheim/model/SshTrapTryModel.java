package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A name tried at the SSH trap by an address, with how often. The password stands here only while the setting keeps it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshTrapTryModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_trap_try");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshTrapTryModel> REF = ModelRef.of(SshTrapTryModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.SSH_TRAP.of("from")).build());

    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.SSH_TRAP.of("as")).build());

    /** "password" or "key". */
    public static final StringField WAY = SCHEMA.addField(StringField.builder().name("way").build());

    /** Only while passwords are kept; the fingerprint for a key. */
    public static final TextField PASSWORD = SCHEMA.addField(TextField.builder().name("password")
        .label(HohenheimMicrocopy.SSH_TRAP.of("trap_password")).build());

    public static final IntegerField TIMES = SCHEMA.addField(IntegerField.builder().name("times")
        .label(HohenheimMicrocopy.SSH_TRAP.of("times")).build());

    public static final DateTimeField FIRST_AT = SCHEMA.addField(DateTimeField.builder().name("first_at")
        .label(HohenheimMicrocopy.SSH_TRAP.of("first")).build());

    public static final DateTimeField LAST_AT = SCHEMA.addField(DateTimeField.builder().name("last_at")
        .label(HohenheimMicrocopy.SSH_TRAP.of("last")).build());

    /** Whether one of them was let in. */
    public static final BooleanField LET_IN = SCHEMA.addField(BooleanField.builder().name("let_in").defaultValue(false).build());

    /** What of ours has this password: a kind of record, never the password or a way to it. */
    public static final StringField OURS = SCHEMA.addField(StringField.builder().name("ours").build());

    public static final BooleanField OURS_TOLD = SCHEMA.addField(BooleanField.builder().name("ours_told").defaultValue(false).build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("name tried", "names tried", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("geprobeerde naam", "geprobeerde namen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshTrapTry"; }

    @Override
    public String getTableName() { return "ssh_trap_tries"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Written by Hohenheim itself, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
