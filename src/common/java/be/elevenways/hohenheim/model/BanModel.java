package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.query.rules.VariableDefinition;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.Map;

/**
 * An IP ban: auto-created by the threat scorer or the spamservice reputation
 * policy, or manual from the admin. A null expires_at means permanent; the
 * kernel expires nftables elements itself, this row is the source of truth.
 */
public class BanModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("ban");
    /** The ban model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<BanModel> REF = ModelRef.of(BanModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final String SOURCE_AUTO = "auto";
    public static final String SOURCE_MANUAL = "manual";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField IP = SCHEMA.addField(StringField.builder().name("ip")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ip"))
        .build());
    public static final StringField REASON = SCHEMA.addField(StringField.builder().name("reason")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ban_reason"))
        .build());
    public static final EnumField SOURCE = SCHEMA.addField(EnumField.builder("source")
        .value(SOURCE_AUTO, v -> v.displayName("Auto")
            .label(HohenheimMicrocopy.BAN_SOURCE.of("auto"))
            .icon("robot").color(ColorHue.ORANGE))
        .value(SOURCE_MANUAL, v -> v.displayName("Manual")
            .label(HohenheimMicrocopy.BAN_SOURCE.of("manual"))
            .icon("pen").color(ColorHue.BLUE))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ban_source"))
        .build());
    /**
     * WHICH traffic this ban refuses; the vocabulary lives on {@link BanScope}, never as a
     * second list of tokens here.
     */
    public static final EnumField SCOPE = SCHEMA.addField(scopeField(BanScope.WEB));

    /**
     * The scope field, one value per {@link BanScope} member and nothing else.
     *
     * @param unsaid what it holds where nobody said it
     */
    public static @NonNull EnumField scopeField(@NonNull BanScope unsaid) {
        EnumField.Builder builder = EnumField.builder("scope");
        for (BanScope scope : BanScope.values()) {
            builder.value(scope.token(), v -> v.displayName(scope.displayName())
                .label(scope.label()).icon(scope.icon()).color(scope.color()));
        }
        return builder.defaultValue(unsaid.token())
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ban_scope"))
            .build();
    }
    public static final StringField EVENT_TYPE = SCHEMA.addField(StringField.builder().name("event_type")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("event_type"))
        .build());
    /**
     * The step of an automatic ban on the ladder of lengths (BanLadder), 0 the lowest: the next ban within a year climbs
     * from it. Null for a ban a person made and for one from before the ladder, which counts as the lowest and by how
     * many there are.
     */
    public static final IntegerField STEP = SCHEMA.addField(IntegerField.builder().name("step").nullable(true).build());
    /**
     * Who may be behind what earned an automatic ban ("program" or "person", BanLadder.Suspect) and where that was seen
     * (a {@link BanScope}'s token): what its scope and length were decided from, so they can be decided again. Null for a
     * ban a person made and for one from before they were stored.
     */
    public static final StringField SUSPECT = SCHEMA.addField(
        StringField.builder().name("suspect").nullable(true).build());
    public static final StringField SEEN_AT = SCHEMA.addField(
        StringField.builder().name("seen_at").nullable(true).build());
    /**
     * Who comes through the address of an automatic ban, as was known of it ({@link AddressUse}): one many people share
     * is banned briefly and from one place alone. Null while nobody could say.
     */
    public static final StringField USED_BY = SCHEMA.addField(
        StringField.builder().name("used_by").nullable(true).build());
    public static final DateTimeField EXPIRES_AT = SCHEMA.addField(
        DateTimeField.builder().name("expires_at")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("expires_at"))
            .build());
    public static final BooleanField ACTIVE = SCHEMA.addField(BooleanField.builder("active")
        .defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("active"))
        .build());
    public static final DateTimeField LIFTED_AT = SCHEMA.addField(
        DateTimeField.builder().name("lifted_at")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("lifted_at"))
            .build());
    public static final StringField LIFTED_BY = SCHEMA.addField(
        StringField.builder().name("lifted_by")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("lifted_by"))
            .build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    static {
        // A ban is an address; the reason is the subtext everywhere it renders.
        SCHEMA.setDisplayFields(IP);
    }

    /** The rule variable of {@link #blockedNow(Instant)}: the list's "Blocked now" filter and the dashboard tile. */
    public static final String BLOCKED_NOW = "blocked_now";

    /**
     * Whether this ban blocks its address NOW: enforced, never lifted, and not past its expiry.
     *
     * AIDEV-NOTE: THE definition the list's filter ({@link #blockedNow(Instant)}), the state cell and Lift's
     * availability read. The stored {@code active} flag alone is not it: the expiry sweep clears it only on its next
     * run, so an expired ban still reads active until then ("Blocked now" once listed a ban whose state read
     * Expired, with Lift offered).
     *
     * @param now the instant asked about, read through {@code Now} by every caller
     */
    public static boolean blockedNow(@NonNull Row ban, @NonNull Instant now) {
        Instant expires = ban.get(EXPIRES_AT);
        return Boolean.TRUE.equals(ban.get(ACTIVE)) && ban.get(LIFTED_AT) == null
            && (expires == null || expires.isAfter(now));
    }

    /**
     * {@link #blockedNow(Row, Instant)} as a query; its negation finds the bans with an empty column too.
     *
     * @param now the instant asked about, read through {@code Now} by every caller
     */
    public static @NonNull Criteria blockedNow(@NonNull Instant now) {
        return Criteria.and(ACTIVE.eq(true), LIFTED_AT.isNull(),
            Criteria.or(EXPIRES_AT.isNull(), EXPIRES_AT.gt(now)));
    }

    /** @return the {@link #BLOCKED_NOW} rule variable, compiled against the clock at query time */
    public static @NonNull VariableDefinition blockedNowVariable() {
        return VariableDefinition.bool(BLOCKED_NOW, (call, context) -> call.truth()
                ? blockedNow(Now.instant()) : Criteria.not(blockedNow(Now.instant())))
            .label(HohenheimMicrocopy.BAN.of("blocked_now"))
            .build();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("ban", "bans", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("blokkade", "blokkades", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Ban"; }

    @Override
    public String getTableName() { return "bans"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
