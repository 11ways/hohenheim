package be.elevenways.hohenheim.test.migration;

import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.migration.Migration;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.common.orm.migration.operation.CreateTableOperation;
import be.elevenways.zenit.common.orm.migration.operation.MigrationOperation;
import be.elevenways.zenit.common.orm.migration.operation.RenameTableOperation;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.EmptyDatabases;
import be.elevenways.zenit.test.support.SchemaSnapshot;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hohenheim's whole migration chain applies on SQLite and on PostgreSQL, every reversible migration rolls back and
 * applies again to the same schema, and both engines end with the same tables, columns, keys and indexes.
 *
 * AIDEV-NOTE: the published M001 creates managed_databases before database_engines, which its foreign key
 * references; PostgreSQL resolves a reference when the table is created, so the chain applies there only through
 * zenit's CreationOrder (the migrations stay byte-identical: HohenheimMigrationPinsTest). The cross-engine compare
 * reads the SchemaSnapshot facts with what is the engine's own spelling taken out: a column's type and size, the
 * nullability of a primary-key column (SQLite reports an INTEGER PRIMARY KEY nullable), the primary key's own index
 * (SQLite's rowid key has none), an index's access method, the cast PostgreSQL appends to a default, PostgreSQL's
 * sequence default on an auto-increment key (SQLite's rowid key numbers itself), the name PostgreSQL gives an inline
 * UNIQUE column ({@code <table>_<column>_key}, where SQLite's autoindex reads as generated), and the origin
 * SQLite alone tells apart (a unique constraint from a unique index).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MigrationChainEnginesTest {

    @RegisterExtension
    static final EmptyDatabases POSTGRES = EmptyDatabases.postgres();

    @Test
    void theChainAppliesRollsBackAndReappliesToOneSchemaOnBothEngines() throws Exception {
        Path file = Files.createTempFile("hohenheim-chain-engines", ".db");
        Files.delete(file);
        SqliteDatasource sqlite = new SqliteDatasource(TestSqliteFiles.url(file));
        SortedMap<String, List<String>> onSqlite;
        try {
            onSqlite = roundTrip(sqlite, "SQLite");
        } finally {
            sqlite.close();
            Files.deleteIfExists(file);
        }
        SortedMap<String, List<String>> onPostgres = roundTrip(POSTGRES.fresh(), "PostgreSQL");

        // 4. Both engines hold the same Hohenheim schema, fact for fact, the engines' own spellings aside.
        assertThat(portable(onPostgres)).as("step 4: PostgreSQL's schema is SQLite's")
            .isEqualTo(portable(onSqlite));
    }

    /**
     * Steps 1 to 3 on one engine.
     *
     * @return the facts of every Hohenheim table after the first migrate
     */
    private static SortedMap<String, List<String>> roundTrip(SqlDatasource datasource, String engine)
            throws Exception {
        List<Migration> own = InstallsAt.hohenheimMigrations(datasource.getDatasourceIdentifier());
        Set<String> tables = tablesOf(own);

        // 1. A fresh database takes the whole discovered chain.
        new MigrationRunner(datasource).migrate().requireSuccess();
        SchemaSnapshot first = SchemaSnapshot.of(datasource, tables::contains);
        assertThat(first.tables()).as("step 1: every Hohenheim table exists on %s", engine)
            .containsAll(tables);

        // 2. Every reversible Hohenheim migration rolls back through its own down().
        List<MigrationKey> reversible = new ArrayList<>();
        for (Migration migration : own) {
            if (migration.getIrreversibleReason() == null) {
                reversible.add(MigrationKey.of(migration));
            }
        }
        assertThat(reversible).as("step 2: everything after the baseline is reversible").hasSize(own.size() - 1);
        new MigrationRunner(datasource).rollback(reversible).requireSuccess();

        // 3. Applied again, they leave exactly the schema of step 1.
        new MigrationRunner(datasource).migrate().requireSuccess();
        SchemaSnapshot.assertSame(first, SchemaSnapshot.of(datasource, tables::contains),
            "step 3: up, down and up again on " + engine);

        SortedMap<String, List<String>> facts = new TreeMap<>();
        for (String table : tables) {
            facts.put(table, first.facts(table));
        }
        return facts;
    }

    /** @return every lower-cased table a Hohenheim migration creates or renames a table to */
    private static Set<String> tablesOf(List<Migration> migrations) {
        Set<String> tables = new TreeSet<>();
        for (Migration migration : migrations) {
            MigrationBuilder builder = new MigrationBuilder();
            migration.up(builder);
            for (MigrationOperation operation : builder.getOperations()) {
                if (operation instanceof CreateTableOperation create) {
                    tables.add(BlastString.lower(create.getTableName()));
                } else if (operation instanceof RenameTableOperation rename) {
                    tables.add(BlastString.lower(rename.getNewName()));
                }
            }
        }
        return tables;
    }

    /** @return the facts with every engine's own spelling taken out (see the class note) */
    private static SortedMap<String, List<String>> portable(SortedMap<String, List<String>> facts) {
        SortedMap<String, List<String>> portable = new TreeMap<>();
        facts.forEach((table, lines) -> {
            List<String> kept = new ArrayList<>();
            for (String line : lines) {
                String fact = line.trim();
                if (fact.startsWith("index ") && fact.contains(" primary-key ")) {
                    continue;
                }
                if (fact.startsWith("column ")) {
                    fact = fact.replaceFirst("^(column \\S+) \\S+\\(\\d+,\\d+\\)", "$1")
                        .replaceFirst("(default='[^']*')::[a-z ]+", "$1")
                        .replaceFirst("default=nextval\\('[a-z0-9_]+'::regclass\\)", "default=null");
                    if (fact.endsWith(" pk")) {
                        fact = fact.replaceFirst(" (not )?null ", " ");
                    }
                }
                fact = fact.replace(" unique-constraint ", " declared ").replaceFirst(" using \\S+", "");
                Matcher inline = INLINE_UNIQUE.matcher(fact);
                if (inline.matches() && inline.group(1).equals(table + "_" + inline.group(2) + "_key")) {
                    fact = "index <generated> declared unique [" + inline.group(2) + "]";
                }
                kept.add(fact);
            }
            kept.sort(null);
            portable.put(table, kept);
        });
        return portable;
    }

    /** An index on one column, its name and column captured: PostgreSQL's inline UNIQUE spells it table_column_key. */
    private static final Pattern INLINE_UNIQUE = Pattern.compile("index (\\S+) declared unique \\[(\\S+)]");
}
