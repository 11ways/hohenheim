package be.elevenways.hohenheim.server.upstream.kinds;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.validation.validator.Range;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * THE home of how much one visitor may ask of one address: each number is a setting, and an address may hold its own
 * value for it, which wins.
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

    private static final List<Limit> LIMITS = List.of(AT_ONCE, PER_MINUTE);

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

        private @NonNull IntegerField field() {
            return IntegerField.builder().name(this.key)
                .validator(Range.of(0, MOST))
                .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(this.key))
                .help(HohenheimMicrocopy.HELP.of(this.key))
                .livePlaceholder(() -> String.valueOf(inForce(null)))
                .build();
        }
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
        schema.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.VISITOR_LIMITS,
            HohenheimMicrocopy.FORM_SECTION.of("visitor_limits_description"),
            LIMITS.stream().map(Limit::key).toList()).afterHostSections());
        return schema;
    }
}
