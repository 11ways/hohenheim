package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The name server an operator's "Set it to" wrote into one app's guest, and where that guest asked for names before
 * it, so switching names off or the network going can say which guests still ask its server.
 *
 * AIDEV-NOTE: written ONLY by that operator action (GuestNameServers.set), never by a page view or the clock: where a
 * guest asks now is a read held in memory (GuestNameServers), never stored. One row per app, gone with its app; a
 * second Set it to keeps the first one's before.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class GuestNameServerModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("guest_name_server");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app whose guest was set, one row per app. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .required().build());

    /** The address written into the guest as its name server. */
    public static final StringField SET_TO = SCHEMA.addField(StringField.builder().name("set_to").required().build());

    /** The longest list of addresses {@link #ASKED_BEFORE} keeps, its column's length (M026_GuestAndNetworkNames). */
    public static final int ASKED_BEFORE_LONGEST = 255;

    /**
     * The addresses the guest asked before, in its order, separated by commas; null when it named none. A longer list
     * is refused in words before anything is written (GuestNameServers.set).
     */
    public static final StringField ASKED_BEFORE = SCHEMA.addField(StringField.builder().name("asked_before")
        .nullable(true).build());

    /** What set them inside the guest before, a {@code GuestResolver} key. */
    public static final StringField RESOLVER_BEFORE = SCHEMA.addField(StringField.builder().name("resolver_before")
        .required().build());

    /** When it was set. */
    public static final DateTimeField SET_AT = SCHEMA.addField(DateTimeField.builder().name("set_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The Set it to operation that writes these rows is recorded; the rows are its bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    /** @return the rows of these apps, at most one per app */
    public @NonNull List<Row> findOfApps(@NonNull Collection<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(INSTANCE_ID.in(instanceIds)).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("name server set", "name servers set", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("gezette naamserver", "gezette naamservers", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "GuestNameServer"; }
    @Override public String getTableName() { return "guest_name_servers"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
