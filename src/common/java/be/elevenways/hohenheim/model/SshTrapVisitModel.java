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
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Somebody who got into the SSH trap.
 *
 * AIDEV-NOTE: the name, the client and every text of its lines were typed by an attacker. They are stored as
 * server StrangerText has them: control characters drawn, nothing that speaks to a terminal or turns a line around.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class SshTrapVisitModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ssh_trap_visit");
    /** The model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SshTrapVisitModel> REF = ModelRef.of(SshTrapVisitModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final UuidField ID = SCHEMA.addField(UuidField.builder().name("id").build());

    /** The trap's own name for it. */
    public static final StringField SESSION = SCHEMA.addField(StringField.builder().name("session").build());

    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.SSH_TRAP.of("from")).build());

    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.SSH_TRAP.of("as")).build());

    /** What its program calls itself. */
    public static final StringField CLIENT = SCHEMA.addField(StringField.builder().name("client")
        .label(HohenheimMicrocopy.SSH_TRAP.of("trap_client")).build());

    /** How many passwords its address had tried, the one let in with it. */
    public static final IntegerField TRIES = SCHEMA.addField(IntegerField.builder().name("tries")
        .label(HohenheimMicrocopy.SSH_TRAP.of("tries_before")).build());

    /** Since when its address was blocked here; null where that was not known. */
    public static final DateTimeField BANNED_SINCE = SCHEMA.addField(DateTimeField.builder().name("banned_since")
        .label(HohenheimMicrocopy.SSH_TRAP.of("blocked_since")).build());

    public static final DateTimeField BEGAN_AT = SCHEMA.addField(DateTimeField.builder().name("began_at")
        .label(HohenheimMicrocopy.SSH_TRAP.of("got_in")).build());

    public static final DateTimeField LAST_AT = SCHEMA.addField(DateTimeField.builder().name("last_at")
        .label(HohenheimMicrocopy.SSH_TRAP.of("last")).build());

    /** Null while it goes on, or when its end was never written. */
    public static final DateTimeField ENDED_AT = SCHEMA.addField(DateTimeField.builder().name("ended_at").build());

    /** Why it ended (server TrapEvent.End). */
    public static final StringField ENDED_WHY = SCHEMA.addField(StringField.builder().name("ended_why").build());

    public static final IntegerField TYPED = SCHEMA.addField(IntegerField.builder().name("typed")
        .label(HohenheimMicrocopy.SSH_TRAP.of("typed")).build());

    public static final IntegerField FETCHED = SCHEMA.addField(IntegerField.builder().name("fetched").build());

    /** Times it asked to pass traffic on. */
    public static final IntegerField PASSED = SCHEMA.addField(IntegerField.builder().name("passed").build());

    /** Files it sent, counted and dropped. */
    public static final IntegerField UPLOADS = SCHEMA.addField(IntegerField.builder().name("uploads")
        .label(HohenheimMicrocopy.SSH_TRAP.of("uploads")).build());

    public static final LongField UPLOAD_BYTES = SCHEMA.addField(LongField.builder().name("upload_bytes").build());

    /** Keys it wrote where they would let somebody in. */
    public static final IntegerField PLANTED = SCHEMA.addField(IntegerField.builder().name("planted").build());

    /** Whether its lines came key by key, as a person types. */
    public static final BooleanField BY_HAND = SCHEMA.addField(BooleanField.builder().name("by_hand").defaultValue(false).build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("visit to the SSH trap", "visits to the SSH trap", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("bezoek aan de SSH-val", "bezoeken aan de SSH-val", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SshTrapVisit"; }

    @Override
    public String getTableName() { return "ssh_trap_visits"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Written by Hohenheim itself, never anybody's change. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
