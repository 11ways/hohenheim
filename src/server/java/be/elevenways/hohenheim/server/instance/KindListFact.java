package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.Field;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One fact a list of one kind's apps shows of each ({@link InstanceKindHandler#listFacts}): its column.
 *
 * @param name  what its value is filed under ({@link InstanceKindHandler#listValues})
 * @param label the column's head, null for the field's own
 * @param field what its values are, which the list then draws and sorts as; null for a value in words
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record KindListFact(@NonNull String name, @Nullable Microcopy label, @Nullable Field<?, ?> field) {

    /** @return a fact of a field's own name, label and type */
    public static @NonNull KindListFact of(@NonNull Field<?, ?> field) {
        return new KindListFact(field.getName(), null, field);
    }

    /** @return a fact whose values are words */
    public static @NonNull KindListFact worded(@NonNull String name, @NonNull Microcopy label) {
        return new KindListFact(name, label, null);
    }
}
