package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * THE read of a record as it stands in storage, soft-deleted rows included.
 *
 * AIDEV-NOTE: sites, instances, preview deployments and managed databases carry SoftDeleteBehaviour, whose
 * before-find hook hides a trashed row from findById and every default find. A write hook or
 * a lifecycle step that compares a write against the STORED row must still see a trashed one:
 * a restore is a trashed-to-live transition and a re-save of a trashed row stays trashed, and
 * reading either as "no stored row" turns it into a CREATE (quota charged twice, every
 * update-only refusal skipped). Every such read comes through here; a default find stays the
 * answer for "is there a LIVE record".
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class StoredRows {

    private StoredRows() {
    }

    /** @return the stored row with this primary key, trashed included, or null when absent */
    public static @Nullable Row byId(@NonNull Model model, @Nullable Object id) {
        return id == null ? null : stored(model, id).first();
    }

    /** @return the stored rows with these primary keys in one read, trashed included; an absent one is left out */
    @SuppressWarnings("unchecked")
    public static @NonNull List<Row> byIds(@NonNull Model model, @NonNull Collection<?> ids) {
        Field<Object, ?> primaryKey = (Field<Object, ?>) model.getPrimaryKeyField();
        return ids.isEmpty() ? List.of()
            : model.find().withTrashed().noCache().where(primaryKey.in((Collection<Object>) ids)).all();
    }

    /** @return the stored version of a row being written, trashed included, or null on a create */
    public static @Nullable Row of(@NonNull Model model, @NonNull Row row) {
        String key = model.getPrimaryKeyField().getName();
        return row.has(key) ? byId(model, row.get(key)) : null;
    }

    /**
     * {@link #of}, the stored row locked for the caller's write transaction where the engine locks rows (on SQLite
     * that transaction is the lock), so a decision read from it cannot go stale before the write.
     */
    public static @Nullable Row lockedOf(@NonNull Model model, @NonNull Row row) {
        String key = model.getPrimaryKeyField().getName();
        return row.has(key) ? lockedById(model, row.get(key)) : null;
    }

    /** {@link #byId}, locked like {@link #lockedOf}. */
    public static @Nullable Row lockedById(@NonNull Model model, @Nullable Object id) {
        return id == null ? null : stored(model, id).forUpdateWhenLockable().first();
    }

    /** @return the stored record a save takes out of the trash, as it stands there; null for any other save */
    public static @Nullable Row restoredBy(@NonNull SaveToDatasource context, @NonNull Model model,
                                           @NonNull DateTimeField deletedAt) {
        Row row = context.getRow();
        if (row == null || !row.isWritten(deletedAt) || row.get(deletedAt.getName()) != null) {
            return null;
        }
        Row stored = of(model, row);
        return stored == null || stored.get(deletedAt) == null ? null : stored;
    }

    /**
     * Refuses a save that takes a record out of the trash while {@code refusal} has words for it as it stands there.
     *
     * @param refusal why the stored record stays in the trash, null when it may leave it
     * @throws Violations those words
     */
    public static void refuseRestore(@NonNull SaveToDatasource context, @NonNull Model model,
                                     @NonNull DateTimeField deletedAt,
                                     @NonNull Function<Row, @Nullable Microcopy> refusal) {
        Row stored = restoredBy(context, model, deletedAt);
        Microcopy words = stored == null ? null : refusal.apply(stored);
        if (words != null) {
            throw Violations.ofForm(words);
        }
    }

    @SuppressWarnings("unchecked")
    private static @NonNull QueryBuilder<Row> stored(@NonNull Model model, @NonNull Object id) {
        Field<Object, ?> primaryKey = (Field<Object, ?>) model.getPrimaryKeyField();
        return model.find().withTrashed().noCache().where(primaryKey.eq(id));
    }
}
