package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * How far a server's recording has come: this server's own (no server), and that of each server whose copy is here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshRecorderModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_recorder");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshRecorderModel> REF = ModelRef.of(SshRecorderModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** The linked server whose copy is kept here; null for this server's own recording. */
    public static final UuidField SERVER_ID = SCHEMA.addField(UuidField.builder().name("server_id").build());

    /** How the recording stands (server SshRecording.Standing). */
    public static final StringField STATE = SCHEMA.addField(StringField.builder().name("state").build());

    /** Up to where this server read what its recorder wrote; null on a copy. */
    public static final StringField READ_TO = SCHEMA.addField(StringField.builder().name("read_to").build());

    /** The last sign-in of sshd's log that is in the rows; null on a copy. */
    public static final DateTimeField LOGGED_TO = SCHEMA.addField(DateTimeField.builder().name("logged_to").build());

    /** Up to which change a copy is complete. */
    public static final LongField HAVE = SCHEMA.addField(LongField.builder().name("have").build());

    /** How many records the kernel had dropped when it was last asked, counted from the start of the machine. */
    public static final LongField DROPPED = SCHEMA.addField(LongField.builder().name("dropped").build());

    /** When it last said anything. */
    public static final DateTimeField HEARD_AT = SCHEMA.addField(DateTimeField.builder().name("heard_at").build());

    /** The standing that was last told to people; null for none. */
    public static final StringField TOLD = SCHEMA.addField(StringField.builder().name("told").build());

    /** The server that keeps this one's copy; null for none. */
    public static final StringField KEPT_ON = SCHEMA.addField(StringField.builder().name("kept_on").build());

    /** Whether the server of a copy lets a model of this one look at it also while only chosen people see that server. */
    public static final BooleanField MAY_BE_CHECKED = SCHEMA.addField(BooleanField.builder().name("may_be_checked")
        .defaultValue(false).build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("SSH recorder", "SSH recorders", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("SSH-opname", "SSH-opnames", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshRecorder"; }

    @Override
    public String getTableName() { return "ssh_recorders"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** The recorder's own rows, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
