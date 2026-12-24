package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a delete for good must take along itself: every row that refers to the deleted one by a foreign key which
 * neither cascades nor lets go.
 *
 * AIDEV-NOTE: the keys are read from the live schema, never listed, so a table a later migration adds is asked about
 * without anybody remembering it: an app or address that ever got an uploaded program could not be deleted for good,
 * as its receipts were forgotten (Nightstrom, 2026-12-24).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HeldReferences {

    /** The foreign keys to one table that hold its row: the database refuses its delete while a row names it. */
    private static final String HOLDING = "SELECT m.name AS child_table, p.\"from\" AS child_column"
        + " FROM sqlite_master m JOIN pragma_foreign_key_list(m.name) p WHERE m.type = 'table' AND p.\"table\" = ?"
        + " AND p.on_delete NOT IN ('CASCADE', 'SET NULL')";

    /** The delete for good of one record. */
    public interface Removal {
        void run() throws Exception;
    }

    private HeldReferences() {
    }

    /**
     * Runs {@code removal} and answers which references it does not take along: a reference counts as taken when the
     * removal asks its table by that very column, or when rows the test planted under it are gone afterwards.
     *
     * AIDEV-NOTE: asked, not deleted: a delete reads what it will take first, and one that finds nothing sends no
     * DELETE. What a test proves gone, it plants.
     *
     * @param parent the table of the deleted record
     * @param id     the deleted record
     * @return each forgotten one as {@code table.column}, sorted
     */
    public static @NonNull Set<String> forgottenBy(@NonNull String parent, int id, @NonNull Removal removal)
            throws Exception {
        SqlDatasource datasource = (SqlDatasource) Models.get(InstanceModel.class).getResolvedDatasource();
        List<String[]> keys = new ArrayList<>();
        Set<String> planted = new TreeSet<>();
        for (Row key : datasource.rawQuery(HOLDING, parent)) {
            String[] held = {String.valueOf(key.get("child_table")), String.valueOf(key.get("child_column"))};
            keys.add(held);
            if (rowsOf(datasource, held, id) > 0) {
                planted.add(held[0] + "." + held[1]);
            }
        }
        DatasourceProbe probe = DatasourceProbe.on(datasource);
        List<String> statements;
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            removal.run();
            statements = probe.preparedStatements();
        }
        Set<String> forgotten = new TreeSet<>();
        for (String[] held : keys) {
            String name = held[0] + "." + held[1];
            boolean taken = planted.contains(name) || statements.stream().anyMatch(sql -> takes(sql, held));
            if (!taken || rowsOf(datasource, held, id) > 0) {
                forgotten.add(name);
            }
        }
        return forgotten;
    }

    private static int rowsOf(@NonNull SqlDatasource datasource, @NonNull String[] held, int id) {
        return datasource.rawQuery("SELECT 1 AS held FROM \"" + held[0] + "\" WHERE \"" + held[1] + "\" = ?", id)
            .size();
    }

    /** @return whether the statement reads, deletes or empties rows of the table it selects by the column */
    private static boolean takes(@NonNull String sql, @NonNull String[] held) {
        return sql.replace("\"", "").toLowerCase(Locale.ROOT)
            .matches("(?s).*\\b(from|update) " + held[0] + "\\b.*\\bwhere\\b.*\\b" + held[1] + "\\b.*");
    }
}
