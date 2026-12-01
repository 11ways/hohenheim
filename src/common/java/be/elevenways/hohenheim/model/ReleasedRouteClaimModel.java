package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * THE released-claim ledger: one immutable row per route claim a site GAVE UP, carrying
 * the claim key, its hostname, the former owner's manage-grant subjects and when the
 * release happened. {@code be.elevenways.hohenheim.server.proxy.ReleasedClaims} owns every
 * read and write; nothing else saves into this table.
 *
 * AIDEV-NOTE: a TABLE, not a RouteClaims-style column, because a released claim frequently
 * has no live row left to hang a column on (the domain row may be gone entirely). It
 * mirrors RouteClaims' key DERIVATION (RouteClaims.keyOf is the one authority -- this table
 * never re-derives a key) but deliberately NOT its unique index: the same hostname can be
 * released, re-claimed and released again any number of times, and a unique claim key would
 * turn the second legitimate release into a hard write failure. Exclusivity is not this
 * table's job -- live_route_key still owns that; this table only remembers WHO let go and
 * WHEN, so the quarantine window can refuse a DIFFERENT owner's takeover.
 *
 * AIDEV-NOTE: no timestamps() on purpose. A row is written once and never updated, so an
 * updated_at column could only ever lie; {@link #RELEASED_AT} is the one time this table
 * has an opinion about.
 */
public class ReleasedRouteClaimModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("released_route_claim");
    /** The released route claim model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<ReleasedRouteClaimModel> REF = ModelRef.of(ReleasedRouteClaimModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a quarantined name is named by in an assistant's tools: "RC12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "RC"));

    static {
        // A hostname a site gave up; "address" names the site now (board FO137), so it is a released hostname.
        AssistantNoun.declare(MODEL_ID, ReleasedRouteClaimModel.class, "released_hostname", "released_address");
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The released route tuple, spelled by {@code RouteClaims.keyOf} -- never re-derived here. */
    public static final StringField CLAIM_KEY = SCHEMA.addField(
        StringField.builder().name("claim_key").filterable(false).build());

    /** The canonical hostname of {@link #CLAIM_KEY}, for the refusal message and the admin list. */
    public static final StringField HOSTNAME = SCHEMA.addField(
        StringField.builder().name("hostname")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("hostname"))
            .build());

    /**
     * The released row's match type, because {@link #CLAIM_KEY} deliberately does not carry
     * one (RouteClaims.keyOf omits it: an exact and a wildcard row on one literal hostname
     * are ONE contested route). Without this column a released REGEX claim reads back as an
     * exact hostname that happens to look like a pattern, matches nothing, and the next
     * tenant carves a host straight out of the space -- see HostnamePatterns.intersect.
     * Null on rows written before M076, which are then judged on the hostname alone.
     */
    public static final EnumField MATCH_TYPE = SCHEMA.addField(
        SiteDomainModel.matchTypeField()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("match_type"))
            .build());

    /** The site that held the claim; kept for the operator's override decision, may be gone. */
    public static final IntegerField FORMER_SITE_ID = SCHEMA.addField(
        IntegerField.builder().name("former_site_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("former_site"))
            .build());

    /**
     * The former owner: the site's {@code manage}-grant subjects, spelled
     * {@code subjectType:subjectId} exactly as {@code HohenheimAccess} spells them,
     * canonically sorted and newline-joined. EMPTY means operator-owned.
     */
    public static final TextField FORMER_SUBJECTS = SCHEMA.addField(
        TextField.builder().name("former_subjects")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("former_owner"))
            .build());

    /** When the claim was given up; the quarantine window is measured from here. */
    public static final DateTimeField RELEASED_AT = SCHEMA.addField(
        DateTimeField.builder().name("released_at")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("released_at"))
            .build());

    static {
        // The hostname is what the claim reserves and what an operator searches for.
        SCHEMA.setDisplayFields(HOSTNAME);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("released route claim", "released route claims", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("vrijgegeven routeclaim", "vrijgegeven routeclaims", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "ReleasedRouteClaim"; }

    @Override
    public String getTableName() { return "released_route_claims"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Plumbing: recorded, kept out of people's feeds. */
    public static final HistoryBehaviour HISTORY =
        SCHEMA.addBehaviour(HistoryBehaviour.optional().changes().internal());
}
