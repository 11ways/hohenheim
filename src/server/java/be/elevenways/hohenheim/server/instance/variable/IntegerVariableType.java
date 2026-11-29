package be.elevenways.hohenheim.server.instance.variable;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.validator.Max;
import be.elevenways.zenit.common.validation.validator.Min;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/** Whole-number variable with optional min/max bounds. */
public final class IntegerVariableType implements VariableTypeHandler {

    public static final Identifier ID = HohenheimIds.id("integer");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    public static final IntegerField MIN = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("min")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_min"))
            .help(HohenheimMicrocopy.HELP.of("variable_min_value"))
            .build());

    public static final IntegerField MAX = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("max")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_max"))
            .help(HohenheimMicrocopy.HELP.of("variable_max_value"))
            .build());

    @Override
    public @NonNull Identifier typeId() { return ID; }

    @Override
    public @NonNull String getDisplayName() { return "Number"; }

    @Override
    public Icon getIcon() { return Icon.of("hashtag"); }

    @Override
    public BadgeColor color() { return ColorHue.BLUE; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public @NonNull Field<?, ?> buildField(@NonNull String key, @NonNull String label, @Nullable String help,
                                           boolean required, @NonNull Map<String, Object> settings) {
        IntegerField.Builder builder = VariableTypeHandler.worded(IntegerField.builder().name(key), label, help);
        if (required) {
            builder.required();
        }
        if (settings.get("min") instanceof Number min) {
            builder.validator(Min.of(min.intValue()));
        }
        if (settings.get("max") instanceof Number max) {
            builder.validator(Max.of(max.intValue()));
        }
        return builder.build();
    }
}
