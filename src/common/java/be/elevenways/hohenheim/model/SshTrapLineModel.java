package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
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
 * One thing a visitor of the SSH trap did: a line typed, a file sent or wanted, a key written. See {@link SshTrapVisitModel}
 * on its texts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshTrapLineModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_trap_line");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshTrapLineModel> REF = ModelRef.of(SshTrapLineModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    public static final UuidField VISIT_ID = SCHEMA.addField(UuidField.builder().name("visit_id").build());

    /** Its place in the visit. */
    public static final IntegerField SEQ = SCHEMA.addField(IntegerField.builder().name("seq")
        .label(HohenheimMicrocopy.SSH_TRAP.of("trap_order")).build());

    public static final DateTimeField AT = SCHEMA.addField(DateTimeField.builder().name("at")
        .label(HohenheimMicrocopy.SSH_TRAP.of("at")).build());

    /** The spool's name for it (server TrapEvent). */
    public static final StringField KIND = SCHEMA.addField(StringField.builder().name("kind").build());

    public static final TextField TEXT = SCHEMA.addField(TextField.builder().name("text")
        .label(HohenheimMicrocopy.SSH_TRAP.of("typed_what")).build());

    /** What it was shown, or the digest of what it sent. */
    public static final TextField ANSWER = SCHEMA.addField(TextField.builder().name("answer")
        .label(HohenheimMicrocopy.SSH_TRAP.of("answer")).build());

    /** How a file came or what was wanted. */
    public static final StringField DETAIL = SCHEMA.addField(StringField.builder().name("detail").build());

    /** The size of a file it sent; the file is not kept. */
    public static final LongField BYTES = SCHEMA.addField(LongField.builder().name("bytes").build());

    public static final BelongsTo<SshTrapVisitModel> VISIT = SCHEMA.addRelation(BelongsTo.to(SshTrapVisitModel.class)
        .name("visit").localKey(VISIT_ID).remoteKey(SshTrapVisitModel.ID).build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("line", "lines", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("regel", "regels", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshTrapLine"; }

    @Override
    public String getTableName() { return "ssh_trap_lines"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Written by Hohenheim itself, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
