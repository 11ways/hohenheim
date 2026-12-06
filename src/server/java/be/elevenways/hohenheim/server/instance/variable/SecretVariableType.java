package be.elevenways.hohenheim.server.instance.variable;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * Secret variable: the value lands ONLY in instance_variables' encrypted
 * {@code secret_value} column, masked on every form surface. With {@code generate} on,
 * a blank submit mints a random token (SecureTokens) instead of failing required --
 * the Velocity forwarding-secret shape.
 */
public final class SecretVariableType implements VariableTypeHandler {

    public static final Identifier ID = HohenheimIds.id("secret");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    public static final BooleanField GENERATE = SETTINGS_SCHEMA.addField(
        BooleanField.builder("generate")
            .defaultValue(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_generate"))
            .help(HohenheimMicrocopy.HELP.of("variable_generate"))
            .build());

    public static final IntegerField GENERATE_BYTES = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("generate_bytes")
            .defaultValue(32)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_generate_bytes"))
            .suffix("bytes")
            .help(HohenheimMicrocopy.HELP.of("variable_secret_bytes"))
            .build());

    /** How the answer reaches the app: its environment (the default) or a file staged into it (VariableDelivery). */
    public static final EnumField DELIVERY = SETTINGS_SCHEMA.addField(
        VariableDelivery.declarableBuilder("delivery")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("variable_delivery"))
            .help(HohenheimMicrocopy.HELP.of("variable_delivery"))
            .build());

    @Override
    public @NonNull Identifier typeId() { return ID; }

    @Override
    public @NonNull String getDisplayName() { return "Secret"; }

    @Override
    public Icon getIcon() { return Icon.of("key"); }

    @Override
    public BadgeColor color() { return ColorHue.ORANGE; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public boolean isSecretValue() { return true; }

    @Override
    public @NonNull Field<?, ?> buildField(@NonNull String key, @NonNull String label, @Nullable String help,
                                           boolean required, @NonNull Map<String, Object> settings) {
        StringField.Builder builder = VariableTypeHandler.worded(StringField.builder().name(key), label, help)
            .secret();
        // A generated secret is never required AT SUBMIT: blank means "mint one".
        if (required && !generates(settings)) {
            builder.required();
        }
        return builder.build();
    }

    /** Whether a blank submit should mint a token for this variable's settings. */
    public static boolean generates(@NonNull Map<String, Object> settings) {
        Object generate = settings.get("generate");
        // The declared default is ON; only an explicit false turns it off.
        return !Boolean.FALSE.equals(generate) && !"false".equals(generate);
    }

    /** @return how the declared secret reaches the app; an unknown delivery is a file nobody reads, never the env */
    public static @NonNull VariableDelivery deliveryOf(@NonNull Map<String, Object> settings) {
        Object declared = settings.get(DELIVERY.getName());
        VariableDelivery delivery = declared == null ? VariableDelivery.ENVIRONMENT : VariableDelivery.of(declared);
        return delivery == VariableDelivery.KEPT ? VariableDelivery.FILE : delivery;
    }

    /** The declared token entropy in bytes (default 32). */
    public static int generateBytes(@NonNull Map<String, Object> settings) {
        return settings.get("generate_bytes") instanceof Number bytes && bytes.intValue() > 0
            ? bytes.intValue() : 32;
    }
}
