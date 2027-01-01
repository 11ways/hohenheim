package be.elevenways.hohenheim.server.upstream.kinds;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.security.CountryListField;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.coerce.PrimitiveCoercion;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.validation.ValidationContext;
import be.elevenways.zenit.common.validation.ValidationResult;
import be.elevenways.zenit.common.validation.validator.Range;
import be.elevenways.zenit.server.microcopy.RegionChoices;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

/**
 * THE home of how much one visitor may ask of one address: each number is a setting, and an address may hold its own
 * value for it, which wins. A verified crawler has limits of its own; a visitor from a watched network, or from a
 * country the address names, has stricter ones. Until a moment the address names, nothing asked there counts against
 * whoever asks it: an evening with many people behind one connection would otherwise shut all of them out.
 *
 * AIDEV-NOTE: the address's values are settings keys declared on each kind that answers with content, as the sharing
 * settings are ({@link SiteSharing} says why): no column, so an address moved to another Hohenheim carries them. A
 * kind that declares none (a redirect, this panel) follows the settings. Only an administrator changes them: the
 * limit protects the server the address is on, so it is no manager's setting (SiteManagerSettings).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteVisitorLimits {

    /** How many requests one visitor may have in flight at one address. */
    public static final Limit AT_ONCE = new Limit("limit_at_once", HohenheimSettings.Security.VISITOR_LIMIT_AT_ONCE);

    /** How many requests one visitor may start at one address in a minute. */
    public static final Limit PER_MINUTE = new Limit("limit_per_minute",
        HohenheimSettings.Security.VISITOR_LIMIT_PER_MINUTE);

    /** How many requests one verified crawler may have in flight at one address. */
    public static final Limit CRAWLER_AT_ONCE = new Limit("crawler_limit_at_once",
        HohenheimSettings.Security.CRAWLER_LIMIT_AT_ONCE);

    /** How many requests one verified crawler may start at one address in a minute. */
    public static final Limit CRAWLER_PER_MINUTE = new Limit("crawler_limit_per_minute",
        HohenheimSettings.Security.CRAWLER_LIMIT_PER_MINUTE);

    private static final List<Limit> LIMITS = List.of(AT_ONCE, PER_MINUTE, CRAWLER_AT_ONCE, CRAWLER_PER_MINUTE);

    /** The stored key of the countries whose visitors have the stricter limits here, as two-letter codes. */
    public static final String STRICTER_COUNTRIES = "stricter_countries";

    /** The stored key of the countries whose visitors are refused here, as two-letter codes. */
    public static final String REFUSED_COUNTRIES = "refused_countries";

    /** The stored key of the moment until which nothing asked here counts against a visitor. */
    public static final String UNCOUNTED_UNTIL = "uncounted_until";

    /** Past this the value is a mistake: 0 is the way to say "no limit". */
    private static final int MOST = 100_000;

    private SiteVisitorLimits() {
    }

    /**
     * One limit: the key an address holds its own value under, and the setting that counts for every other address.
     */
    public record Limit(@NonNull String key, @NonNull SettingDefinition<Integer> setting) {

        /** @return the address's own value among its settings, null when it leaves this limit to the setting */
        public @Nullable Integer ownOf(@Nullable Map<String, Object> siteSettings) {
            return siteSettings == null ? null : RawValues.parsedInt(siteSettings.get(this.key));
        }

        /**
         * @param own the address's own value, null when it has none
         * @return the number in force now, 0 for no limit
         */
        public int inForce(@Nullable Integer own) {
            Integer value = own != null ? own : Zenit.SETTINGS_VALUES.getValue(this.setting);
            return value == null ? 0 : Math.max(0, value);
        }

        /** @return the number in force at an address with these settings, read anew at each question */
        public @NonNull IntSupplier at(@Nullable Map<String, Object> siteSettings) {
            Integer own = this.ownOf(siteSettings);
            return () -> this.inForce(own);
        }

        private @NonNull IntegerField field() {
            return IntegerField.builder().name(this.key)
                .validator(Range.of(0, MOST))
                .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(this.key))
                .help(HohenheimMicrocopy.HELP.of(this.key))
                .livePlaceholder(() -> String.valueOf(inForce(null)))
                .build();
        }
    }

    /** @return how many requests a visitor from a watched network may have in flight where these settings hold */
    public static @NonNull IntSupplier watchedAtOnce(@Nullable Map<String, Object> siteSettings) {
        return stricter(AT_ONCE, siteSettings, HohenheimSettings.Security.WATCHED_LIMIT_AT_ONCE);
    }

    /** @return how many requests such a visitor may start there in a minute */
    public static @NonNull IntSupplier watchedPerMinute(@Nullable Map<String, Object> siteSettings) {
        return stricter(PER_MINUTE, siteSettings, HohenheimSettings.Security.WATCHED_LIMIT_PER_MINUTE);
    }

    private static @NonNull IntSupplier stricter(@NonNull Limit ordinary, @Nullable Map<String, Object> siteSettings,
                                                 @NonNull SettingDefinition<Integer> watched) {
        Integer own = ordinary.ownOf(siteSettings);
        return () -> stricter(own, ordinary.inForce(null),
            Objects.requireNonNullElse(Zenit.SETTINGS_VALUES.getValue(watched), 0));
    }

    /**
     * The limit of a watched visitor, never past the ordinary one. An address with its own ordinary limit has no second
     * field for it: its watched limit is stricter by as much as the settings' is.
     *
     * @param own      the address's own ordinary limit, null when it follows the setting
     * @param ordinary the ordinary setting, 0 for no limit
     * @param watched  the watched setting; 0 or less makes no difference between the two
     * @return the limit, 0 for none
     */
    static int stricter(@Nullable Integer own, int ordinary, int watched) {
        if (watched <= 0) {
            return own == null ? ordinary : Math.max(0, own);
        }
        if (own == null) {
            return ordinary <= 0 ? watched : Math.min(watched, ordinary);
        }
        if (own <= 0) {
            return 0;
        }
        return ordinary <= 0 ? Math.min(own, watched) : (int) Math.clamp((long) own * watched / ordinary, 1, own);
    }

    /** @return the countries an address with these settings is stricter for, in upper case; empty for none */
    public static @NonNull Set<String> stricterCountriesOf(@Nullable Map<String, Object> siteSettings) {
        return countriesOf(siteSettings, STRICTER_COUNTRIES);
    }

    /** @return the countries an address with these settings refuses, in upper case; empty for none */
    public static @NonNull Set<String> refusedCountriesOf(@Nullable Map<String, Object> siteSettings) {
        return countriesOf(siteSettings, REFUSED_COUNTRIES);
    }

    /**
     * AIDEV-NOTE: a moment and no switch beside it, so it always ends by itself: nobody has to remember to switch the
     * protection on again.
     *
     * @return until when nothing asked at an address with these settings counts against its visitors, null when
     *         everything does
     */
    public static @Nullable Instant uncountedUntilOf(@Nullable Map<String, Object> siteSettings) {
        return siteSettings == null ? null
            : PrimitiveCoercion.toInstant(siteSettings.get(UNCOUNTED_UNTIL)).valueOr(null);
    }

    private static @NonNull Set<String> countriesOf(@Nullable Map<String, Object> siteSettings, @NonNull String key) {
        Object stored = siteSettings == null ? null : siteSettings.get(key);
        Set<String> countries = new HashSet<>();
        for (String code : PrimitiveCoercion.toTrimmedTextList(stored)) {
            countries.add(BlastString.upper(code));
        }
        return Set.copyOf(countries);
    }

    private static @NonNull ListField<String> countries(@NonNull String key) {
        StringField country = StringField.builder("country").validator(SiteVisitorLimits::refuseNoCountry).build();
        return CountryListField.of(country).name(key)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(key))
            .help(HohenheimMicrocopy.HELP.of(key))
            .build();
    }

    private static @NonNull ValidationResult refuseNoCountry(@Nullable String code, @NonNull ValidationContext context) {
        return code == null || code.isBlank() || RegionChoices.offeredOrNull(code) != null ? ValidationResult.valid()
            : ValidationResult.invalid(HohenheimMicrocopy.VIOLATIONS.of("country_code_unknown")
                .withArg("code", code.strip()));
    }

    /**
     * Declares the address's own limits on a kind's settings schema, folded in one section after the site form's own.
     *
     * @return the schema
     */
    static @NonNull Schema addTo(@NonNull Schema schema) {
        for (Limit limit : LIMITS) {
            schema.addField(limit.field());
        }
        schema.addField(countries(STRICTER_COUNTRIES));
        schema.addField(countries(REFUSED_COUNTRIES));
        schema.addField(DateTimeField.builder().name(UNCOUNTED_UNTIL)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(UNCOUNTED_UNTIL))
            .help(HohenheimMicrocopy.HELP.of(UNCOUNTED_UNTIL))
            .build());
        schema.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.VISITOR_LIMITS,
            HohenheimMicrocopy.FORM_SECTION.of("visitor_limits_description"),
            Stream.concat(LIMITS.stream().map(Limit::key),
                Stream.of(STRICTER_COUNTRIES, REFUSED_COUNTRIES, UNCOUNTED_UNTIL)).toList())
            .afterHostSections());
        return schema;
    }
}
