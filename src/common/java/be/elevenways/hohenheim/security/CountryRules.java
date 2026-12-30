package be.elevenways.hohenheim.security;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What the settings that name countries ask of the server: which countries a reader picks from, and whom a list would
 * shut out.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface CountryRules {

    /** The settings that close something for a country. */
    enum Rule {
        /** Only these countries sign in over SSH. */
        SSH,
        /** Nothing here answers these countries. */
        REFUSED
    }

    /** Offers and judges nothing: the browser, which draws what the server resolved. */
    CountryRules NONE = new CountryRules() {
        @Override
        public @NonNull List<FieldOption<String>> offered(@NonNull AccessContext reader) {
            return List.of();
        }

        @Override
        public @Nullable Microcopy shutsOut(@NonNull Rule rule, @Nullable List<String> countries) {
            return null;
        }
    };

    PlatformSeam<CountryRules> SEAM = PlatformSeam.withDefault(CountryRules.class, NONE);

    /** @return every country by its name in the reader's language, its two-letter code the value */
    @NonNull List<FieldOption<String>> offered(@NonNull AccessContext reader);

    /**
     * @return what a person is told before the rule takes these countries: that it closes the address they are on, or
     *         addresses somebody signed in from lately, and how many; null when it closes none of those
     */
    @Nullable Microcopy shutsOut(@NonNull Rule rule, @Nullable List<String> countries);

    /** @return the countries a picker offers, asked at each render */
    static @NonNull OptionSource<String> options() {
        return OptionSource.dynamic(context -> SEAM.require().offered(context.accessContext()));
    }
}
