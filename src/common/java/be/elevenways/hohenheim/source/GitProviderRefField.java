package be.elevenways.hohenheim.source;

import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.JsonSchemaType;
import be.elevenways.zenit.common.edit.submit.CoercionContext;
import be.elevenways.zenit.common.edit.submit.CoercionOutcome;
import be.elevenways.zenit.common.edit.submit.FieldSubmitCoercion;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.validation.ValidationContext;
import be.elevenways.zenit.common.validation.ValidationMicrocopy;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * Reference to a {@code GitProviderModel} row from inside a JSON sub-schema
 * (where no BelongsTo relation can exist): a marker IntegerField subclass whose
 * form entry derives to a select over the registered providers (see
 * {@link GitPickerFormEntries}). Declare model constants as {@code IntegerField}.
 *
 * AIDEV-NOTE: it stores the id of a row of this server, but a pick may post a connection's code: one of the cluster's
 * connections this server does not hold yet, which its coercion translates into the copy it brings here
 * ({@link GitConnectionPicks#resolve}). That one translation serves the panel's form and an assistant's tool alike (a
 * tool's code reaches it as the id core's record input resolved it to, the copy brought before).
 */
public class GitProviderRefField extends IntegerField implements FieldSubmitCoercion<Integer> {

    protected GitProviderRefField(Builder builder) {
        super(builder);
    }

    public static Builder builder(String name) {
        Builder builder = new Builder();
        builder.name(name);
        return builder;
    }

    /** @return the integer it stores, as every integer is drawn for an assistant */
    @Override
    public @NonNull Map<String, Object> jsonScalarSchema() {
        return Map.of("type", JsonSchemaType.INTEGER.token());
    }

    @Override
    public @NonNull CoercionOutcome<Integer> coerceSubmitted(@NonNull Object raw, @NonNull CoercionContext ctx) {
        if (raw instanceof Number number && number.doubleValue() == number.intValue()) {
            return CoercionOutcome.valid(number.intValue());
        }
        if (raw instanceof CharSequence chars) {
            String text = chars.toString().strip();
            if (text.isEmpty()) {
                return CoercionOutcome.valid(null);
            }
            Integer id = idOf(text);
            if (id != null) {
                return CoercionOutcome.valid(id);
            }
            try {
                Integer picked = GitConnectionPicks.SEAM.require().resolve(text, ctx.editContext());
                if (picked != null) {
                    return CoercionOutcome.valid(picked);
                }
            } catch (Violations refused) {
                for (Violation violation : refused.all()) {
                    ctx.violations().add(Violation.of(validation(ctx), raw, violation.message()));
                }
                return CoercionOutcome.invalid();
            }
        }
        ctx.violations().add(Violation.of(validation(ctx), raw,
            ValidationMicrocopy.of(SubmittedValueCoercion.INVALID_INTEGER_MESSAGE_KEY)
                .withArg("field", FieldLabels.labelFor(this))));
        return CoercionOutcome.invalid();
    }

    private @NonNull ValidationContext validation(@NonNull CoercionContext ctx) {
        return ValidationContext.builder(getName()).path(ctx.path()).field(this).build();
    }

    /** @return the id a text of digits spells, null for any other text */
    private static @Nullable Integer idOf(@NonNull String text) {
        for (int index = 0; index < text.length(); index++) {
            if (!Character.isDigit(text.charAt(index))) {
                return null;
            }
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException tooLarge) {
            return null;
        }
    }

    public static class Builder extends IntegerField.Builder {

        @Override
        protected GitProviderRefField buildField() {
            return new GitProviderRefField(this);
        }
    }
}
