package be.elevenways.hohenheim.security;

import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A list of countries, stored as two-letter codes and picked by name from a searchable list ({@link CountryRules}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class CountryListField extends ListField<String> {

    /** Auto-load sentinel; reading it registers the picker. */
    public static final boolean LOADED = register();

    protected CountryListField(ListField.Builder<String> builder) {
        super(builder);
    }

    /** @param country the field of one code, which judges it */
    public static ListField.@NonNull Builder<String> of(@NonNull StringField country) {
        return new Builder().itemField(country).unordered();
    }

    private static class Builder extends ListField.Builder<String> {
        @Override
        public CountryListField buildField() {
            return new CountryListField(this);
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean register() {
        FieldFormEntryRegistry.INSTANCE.register(CountryListField.class, field -> Array.of(field,
            (Field<String, ?>) field.getItemField()).options(CountryRules.options()).build());
        return true;
    }
}
