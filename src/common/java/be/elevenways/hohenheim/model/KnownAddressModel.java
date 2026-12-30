package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * An address somebody signed in from lately, so automatic bans leave the people behind it alone (KnownPeople).
 *
 * AIDEV-NOTE: the address and its last days, NOTHING about who, no account, no site and no time of day, and the row goes
 * once both days are a month old: it exists to spare a person a ban, never to tell where a person was.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class KnownAddressModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("known_address");

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /**
     * The address as a ban would store it: an IPv4 address, or an IPv6 address's /64. One row each, and one more with
     * "sftp " before it where somebody signed in over SFTP, its day in {@link #SITE_ON}.
     */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address").required().build());

    /** The last day somebody signed in used this Hohenheim's own panel or tools from here; null when nobody did. */
    public static final DateField PANEL_ON = SCHEMA.addField(DateField.builder("panel_on").nullable(true).build());

    /** The last day somebody got into a site served here, or for an SFTP row its SFTP, from this address; else null. */
    public static final DateField SITE_ON = SCHEMA.addField(DateField.builder("site_on").nullable(true).build());

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("known address", "known addresses", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("bekend adres", "bekende adressen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "KnownAddress"; }
    @Override public String getTableName() { return "known_addresses"; }
    @Override public Schema getSchema() { return SCHEMA; }
    @Override public Long getQueryCacheDuration() { return 0L; }
}
