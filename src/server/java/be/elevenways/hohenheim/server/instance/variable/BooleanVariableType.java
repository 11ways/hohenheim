package be.elevenways.hohenheim.server.instance.variable;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/** On/off variable; stores "true"/"false". */
public final class BooleanVariableType implements VariableTypeHandler {

    public static final Identifier ID = HohenheimIds.id("boolean");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    @Override
    public @NonNull Identifier typeId() { return ID; }

    @Override
    public @NonNull String getDisplayName() { return "Switch"; }

    @Override
    public Icon getIcon() { return Icon.of("toggle-on"); }

    @Override
    public BadgeColor color() { return ColorHue.GREEN; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public @NonNull Field<?, ?> buildField(@NonNull String key, @NonNull String label, @Nullable String help,
                                           boolean required, @NonNull Map<String, Object> settings) {
        // Required is meaningless for a switch (absent = false); it is not applied.
        return VariableTypeHandler.worded(BooleanField.builder(key), label, help).build();
    }

    @Override
    public String toStoredString(Object coerced) {
        // Unanswered stays unanswered, so the declared default fills it; a form's switch always answers (its hidden
        // false), so only a caller that left the question out reaches null.
        return coerced == null ? null : Boolean.TRUE.equals(coerced) ? "true" : "false";
    }
}
