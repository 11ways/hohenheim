package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.RouteScope;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The name a database is shown by ({@link TenantDatabases#shownName}) where a row action's confirmation says it: such
 * a confirmation is drawn for every listed row, so the names of the page a list drew the row on are read once for the
 * request ({@link PartsReads#pageOf}), never once per row.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class PageShownNames {

    /** Request memo of the names, by row identity: one row object stands on one rendered page. */
    private static final IdentifierKey<Map<Row, @Nullable String>> NAMES =
        IdentifierKey.of("hohenheim", "page_shown_database_names");

    private PageShownNames() {
    }

    /** @return the name the database is shown by, its page's names read once */
    static @Nullable String ofDatabase(@NonNull Row database) {
        return of(database, TenantDatabases::shownNamesOf);
    }

    /** @return the name the dump's database is shown by, else the name the dump kept of it; its page's read once */
    static @Nullable String ofDump(@NonNull Row dump) {
        return of(dump, dumps -> {
            List<Integer> ids = new ArrayList<>();
            for (Row row : dumps) {
                if (row.get(DatabaseDumpModel.DATABASE_ID) instanceof Integer id) ids.add(id);
            }
            List<Row> databases = ids.isEmpty() ? List.of()
                : Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.in(ids)).all();
            Function<Row, @Nullable String> names = TenantDatabases.shownNamesOf(databases);
            Map<Object, Row> byId = new HashMap<>();
            for (Row database : databases) byId.put(database.get(DatabaseModel.ID), database);
            return row -> {
                Row database = byId.get(row.get(DatabaseDumpModel.DATABASE_ID));
                return database != null ? names.apply(database) : row.get(DatabaseDumpModel.DATABASE_NAME);
            };
        });
    }

    /** @param named the names of a page of such rows, read at once */
    private static @Nullable String of(@NonNull Row row,
                                       @NonNull Function<List<Row>, Function<Row, @Nullable String>> named) {
        Conduit conduit = RouteScope.currentConduit();
        if (conduit == null) {
            return named.apply(List.of(row)).apply(row);
        }
        Map<Row, @Nullable String> memo = conduit.memo(NAMES, IdentityHashMap::new);
        if (!memo.containsKey(row)) {
            List<Row> page = PartsReads.pageOf(conduit, row);
            Function<Row, @Nullable String> names = named.apply(page);
            for (Row listed : page) {
                memo.put(listed, names.apply(listed));
            }
        }
        return memo.get(row);
    }
}
