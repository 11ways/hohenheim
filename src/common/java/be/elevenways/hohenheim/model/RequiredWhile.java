package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.validation.Validator;
import be.elevenways.zenit.common.validation.validator.Required;
import be.elevenways.zenit.common.validation.validator.When;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A field required only while a sibling chooses one member (a channel's kind, a dynamic DNS name's way), so the form
 * names every missing field of the chosen member at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RequiredWhile {

    private RequiredWhile() {
    }

    /**
     * @param sibling    the name of the field that chooses
     * @param member     the value it holds while this field is required
     * @param blankMeans the member a row holding none chooses (the sibling's default)
     * @return a Required judged only while {@code sibling} holds {@code member}
     */
    public static @NonNull Validator<Object> chosen(@NonNull String sibling, @NonNull String member,
                                                    @NonNull String blankMeans) {
        return When.of((value, context) -> {
            Object said = context.sibling(sibling);
            String chosen = said == null || said.toString().isBlank() ? blankMeans : said.toString();
            return member.equals(chosen);
        }, Required.instance());
    }
}
