package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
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
 * How the SSH trap of this server stands, and how far what it wrote was read. One row at most.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshTrapModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_trap");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshTrapModel> REF = ModelRef.of(SshTrapModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** How it stands (server SshTrap.Standing). */
    public static final StringField STANDING = SCHEMA.addField(StringField.builder().name("standing").build());

    /** Since when it stands so. */
    public static final DateTimeField SINCE = SCHEMA.addField(DateTimeField.builder().name("since").build());

    /** When the machine that stands now was made; null while there is none. */
    public static final DateTimeField MADE_AT = SCHEMA.addField(DateTimeField.builder().name("made_at").build());

    /** Which program it was made with. */
    public static final StringField PROGRAM = SCHEMA.addField(StringField.builder().name("program").build());

    /** What it was told of our own addresses, as a digest. */
    public static final StringField DOOR = SCHEMA.addField(StringField.builder().name("door").build());

    /** The machine's address on its own network. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address").build());

    /** The file of its spool the last reading stopped in. */
    public static final StringField READ_FILE = SCHEMA.addField(StringField.builder().name("read_file").build());

    public static final LongField READ_OFFSET = SCHEMA.addField(LongField.builder().name("read_offset").build());

    /** Lines nobody could read. */
    public static final LongField UNREADABLE = SCHEMA.addField(LongField.builder().name("unreadable").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("SSH trap", "SSH traps", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("SSH-val", "SSH-vallen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshTrap"; }

    @Override
    public String getTableName() { return "ssh_traps"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Written by Hohenheim itself, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
