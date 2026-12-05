package be.elevenways.hohenheim.server;

import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The names of records by their ids, read in one query however many ids are asked.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RecordNames {

    private RecordNames() {
    }

    /** @return the name of each record of the model whose id is asked, by id; an id no record has is absent */
    public static @NonNull Map<Integer, String> byId(@NonNull Class<? extends Model> model,
                                                     @NonNull Field<Integer, ?> id, @NonNull Field<String, ?> name,
                                                     @NonNull Collection<Integer> ids) {
        Map<Integer, String> names = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return names;
        }
        for (Row row : Models.get(model).find().where(id.in(new ArrayList<>(ids))).all()) {
            names.put(row.get(id), String.valueOf((Object) row.get(name)));
        }
        return names;
    }
}
