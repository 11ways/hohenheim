package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Objects;

/**
 * One unique index of a table as its migration declares it: its model, its name and its columns, so a refused write is
 * told apart from another index's by the framework's classification of the refusal, whichever engine refused it.
 *
 * AIDEV-NOTE: PostgreSQL names the index, SQLite only its columns (DuplicateKeyException#getColumnNames); a refusal
 * of a write to another table, or naming neither, is no refusal of this key.
 *
 * @param model   the model whose table holds the index
 * @param index   the index's name
 * @param columns its columns, in its declared order
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record UniqueKey(@NonNull Class<? extends Model> model, @NonNull String index, @NonNull List<String> columns) {

    public UniqueKey {
        Objects.requireNonNull(model, "model cannot be null");
        Objects.requireNonNull(index, "index cannot be null");
        columns = List.copyOf(columns);
    }

    /** @return the key of this index of the model's table over these columns */
    public static @NonNull UniqueKey of(@NonNull Class<? extends Model> model, @NonNull String index,
                                        @NonNull String... columns) {
        return new UniqueKey(model, index, List.of(columns));
    }

    /** @return whether this index is the one that refused the write */
    public boolean refused(@NonNull DuplicateKeyException lost) {
        if (!Models.get(this.model).getTableName().equalsIgnoreCase(lost.getTableName())) {
            return false;
        }
        String named = lost.getConstraintName();
        return named != null ? named.equals(this.index) : lost.getColumnNames().equals(this.columns);
    }
}
