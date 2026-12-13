package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.PsqlInputScan;
import be.elevenways.hohenheim.server.database.RestoreFailure;
import be.elevenways.zenit.common.Zenit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a dump says about the databases it holds is read from its head alone: the header scan that refuses a text dump
 * creating or connecting to a database of its own stops at the first table or data, never mistakes a data row for a
 * statement; an archive's databases are read from its prelude. A PostgreSQL load's scan reads the whole dump as psql
 * splits it and names the first statement that would break the one transaction its load runs in, drop the extensions
 * Hohenheim makes beside others, hold a statement's head past its limit or read strings otherwise than it does, while
 * pg_dump's own output passes, and the load's own stream fails on each alike; the same reading blanks the statements
 * about the extensions Hohenheim makes itself, bare or quoted, keeping every other byte and the dump's length, but
 * lets a trusted one's CREATE EXTENSION IF NOT EXISTS run.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DumpHeaderScanTest {

    private static final ManagedDatabase.Engine MONGO = ManagedDatabase.Engine.MONGO;

    private static final Path ARCHIVES = DumpTargetFixture.MONGO_ARCHIVES;

    @Test
    void anArchiveNamesTheDatabasesItHoldsInItsPrelude() throws IOException {
        // 1. An archive of one database names it, whatever the database it is loaded into is called.
        assertThat(MONGO.archivedDatabases(DumpSource.file(ARCHIVES.resolve("one-database.archive"))))
            .as("step 1: the one database").containsExactly("srcdb");

        // 2. An archive of a whole server names every database, admin included, each once.
        assertThat(MONGO.archivedDatabases(DumpSource.file(ARCHIVES.resolve("whole-server.archive"))))
            .as("step 2: every database of the server").containsExactlyInAnyOrder("admin", "second", "srcdb", "target");

        // 3. A database without collections dumps an archive that names none.
        assertThat(MONGO.archivedDatabases(DumpSource.file(ARCHIVES.resolve("no-collections.archive"))))
            .as("step 3: no collection, no name").isEmpty();

        // 4. A gzip stream, a text dump, an archive cut inside its prelude and an empty file are no archive.
        byte[] whole = Files.readAllBytes(ARCHIVES.resolve("one-database.archive"));
        for (byte[] broken : List.of(Files.readAllBytes(ARCHIVES.resolve("one-database.archive.gz")),
                "CREATE TABLE a (x integer);\n".getBytes(StandardCharsets.ISO_8859_1), Arrays.copyOf(whole, 150),
                new byte[0])) {
            Path file = Files.createTempFile("archive-scan", ".archive");
            try {
                Files.write(file, broken);
                assertThatThrownBy(() -> MONGO.archivedDatabases(DumpSource.file(file)))
                    .as("step 4: %s bytes are no mongodump archive", broken.length)
                    .isInstanceOf(IOException.class).hasMessageStartingWith("not a mongodump archive");
            } finally {
                Files.deleteIfExists(file);
            }
        }

        // 5. The engines whose dumps are text or an RDB name no database in an archive.
        assertThat(POSTGRES.archivedDatabases(DumpSource.file(ARCHIVES.resolve("one-database.archive"))))
            .as("step 5: not asked of a text dump").isNull();
    }


    private static final ManagedDatabase.Engine POSTGRES = ManagedDatabase.Engine.POSTGRES;
    private static final ManagedDatabase.Engine MYSQL = ManagedDatabase.Engine.MYSQL;

    @Test
    void theScanFindsAHeaderSwitchAndStopsAtTheFirstTableOrData() throws IOException {
        // 1. A pg_dump --create header names its CREATE DATABASE and its \connect.
        assertThat(scan(POSTGRES, "SET client_encoding = 'UTF8';\nCREATE DATABASE shop WITH TEMPLATE = template0;\n"))
            .as("step 1: CREATE DATABASE").isEqualTo("CREATE DATABASE shop WITH TEMPLATE = template0;");
        assertThat(scan(POSTGRES, "SET x = 1;\r\n\\connect shop\r\nCREATE TABLE a (x integer);\n"))
            .as("step 1: \\connect, CRLF lines too").isEqualTo("\\connect shop");

        // 2. Every table and data start ends the header, so a switch after it is data, never a statement.
        for (String start : new String[]{"CREATE TABLE a (x integer);", "CREATE UNLOGGED TABLE a (x integer);",
                "CREATE FOREIGN TABLE a (x integer) SERVER s;", "COPY public.a (x) FROM stdin;",
                "INSERT INTO a VALUES (1);", "-- Data for Name: a; Type: TABLE DATA; Schema: public; Owner: app"}) {
            assertThat(scan(POSTGRES, "SET x = 1;\n" + start + "\n\\connect other\nCREATE DATABASE other;\n"))
                .as("step 2: '%s' ends the header", start).isNull();
        }

        // 3. MySQL's USE counts only as a statement on a line of its own, never inside a data row.
        assertThat(scan(MYSQL, "-- MySQL dump\nUSE `shop`;\nCREATE TABLE a (x int);\n"))
            .as("step 3: a USE statement").isEqualTo("USE `shop`;");
        assertThat(scan(MYSQL, "-- MySQL dump\n  USE `shop`;\nUSE shop and more\n"))
            .as("step 3: an indented or unquoted USE line is no statement").isNull();
        for (String start : new String[]{"CREATE TABLE a (x int);", "LOCK TABLES `a` WRITE;",
                "INSERT INTO `a` VALUES (1);", "-- Dumping data for table `a`"}) {
            assertThat(scan(MYSQL, "-- MySQL dump\n" + start + "\nUSE `other`;\nCREATE DATABASE other;\n"))
                .as("step 3: '%s' ends the header", start).isNull();
        }
        assertThat(scan(MYSQL, "-- MySQL dump\nCREATE DATABASE /*!32312 IF NOT EXISTS*/ `shop`;\n"))
            .as("step 3: CREATE DATABASE").startsWith("CREATE DATABASE ");

        // 4. A header of 17 MiB with no newline at all is read in chunks and given up at the cap: the switch past it
        //    is never seen, and the scan answers instead of holding the whole line.
        Path huge = Files.createTempFile("header-scan", ".sql");
        try {
            try (Writer out = Files.newBufferedWriter(huge, StandardCharsets.ISO_8859_1)) {
                char[] filler = new char[1 << 20];
                Arrays.fill(filler, 'x');
                for (int i = 0; i < 17; i++) {
                    out.write(filler);
                }
                out.write("\nCREATE DATABASE late;\n");
            }
            assertThat(POSTGRES.databaseSwitchIn(DumpSource.file(huge))).as("step 4: nothing past the cap is read")
                .isNull();
        } finally {
            Files.deleteIfExists(huge);
        }
    }

    private static String scan(ManagedDatabase.Engine engine, String dump) throws IOException {
        Path file = Files.createTempFile("header-scan", ".sql");
        try {
            Files.writeString(file, dump, StandardCharsets.ISO_8859_1);
            return engine.databaseSwitchIn(DumpSource.file(file));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** A pg_dump-shaped dump whose strings, comments, function bodies and COPY rows hold every refused word. */
    private static final String PG_DUMP_SHAPED = "\\restrict k3y\n"
        + "SET statement_timeout = 0;\n"
        + "SET standard_conforming_strings = on;\n"
        + "SELECT pg_catalog.set_config('search_path', '', false);\n"
        + "CREATE FUNCTION public.f() RETURNS integer LANGUAGE plpgsql AS $_$\nBEGIN\n  COMMIT;\n  RETURN 1;\n"
        + "END\n$_$;\n"
        + "CREATE OR REPLACE PROCEDURE public.p() LANGUAGE sql\nBEGIN ATOMIC\n  SELECT 1;\n  SELECT CASE WHEN true"
        + " THEN 1 END;\nEND;\n"
        + "CREATE TABLE public.t (a text, b text);\n"
        + "COPY public.t (a, b) FROM stdin;\nCOMMIT;\t\\.x\nBEGIN\t\\\\c other\n\\.\n"
        + "SELECT 'ROLLBACK; it''s', E'\\' END;', \"COMMIT\".x FROM (SELECT 1 AS x) AS \"COMMIT\";\n"
        + "-- COMMIT;\n/* ROLLBACK; /* nested END; */ BEGIN; */\n"
        + "PREPARE q AS SELECT $1::int;\n"
        + "\\unrestrict k3y\n";

    private static final String OWN = "database_dump_own_transaction";

    /** Every row: a plain SQL dump, what its load's scan refuses in it ({@code null}: nothing) and in which words. */
    static Stream<Arguments> loadScanRows() {
        return Stream.of(
            Arguments.of("pg_dump's own output, every refused word quoted, commented, in a body or a COPY row",
                PG_DUMP_SHAPED, null, null),
            Arguments.of("a COMMIT of its own", "SELECT 1;\nCOMMIT;\n", "Dump runs COMMIT on line 2,", OWN),
            Arguments.of("a BEGIN in lower case, indented", "  begin;\nSELECT 1;\n", "Dump runs BEGIN on line 1,", OWN),
            Arguments.of("END after a comment", "/* note */ END;\n", "Dump runs END on line 1,", OWN),
            Arguments.of("START TRANSACTION", "SELECT 1;\nSTART TRANSACTION;\n", "Dump runs START on line 2,", OWN),
            Arguments.of("PREPARE TRANSACTION", "PREPARE TRANSACTION 'x';\n", "Dump runs PREPARE TRANSACTION on"
                + " line 1,", OWN),
            Arguments.of("a ROLLBACK once the COPY data ended", "COPY t FROM stdin;\n1\n\\.\nROLLBACK;\n",
                "Dump runs ROLLBACK on line 4,", OWN),
            Arguments.of("ABORT after a dollar quote holding a COMMIT", "SELECT $tag$ COMMIT; $tag$;\nABORT;\n",
                "Dump runs ABORT on line 2,", OWN),
            Arguments.of("\\c to another database", "SELECT 1;\n\\c other\n", "Dump runs \\c on line 2,", OWN),
            Arguments.of("\\connect", "\\connect other\n", "Dump runs \\connect on line 1,", OWN),
            Arguments.of("a shell escape", "SELECT 1;\n\\! touch /tmp/x\n", "Dump runs \\! on line 2,", OWN),
            Arguments.of("\\. outside COPY data", "SELECT 1;\n\\.\n", "Dump runs \\. on line 2,", OWN),
            Arguments.of("a drop of vector first, then another extension", "DROP EXTENSION IF EXISTS vector, hstore;\n",
                "Dump drops vector together with hstore in the statement on line 1;", "database_dump_extensions_mixed"),
            Arguments.of("a drop of another extension first, then vector quoted",
                "SELECT 1;\nDROP EXTENSION hstore,\n  \"vector\" CASCADE;\n",
                "Dump drops vector together with hstore in the statement on line 2;", "database_dump_extensions_mixed"),
            Arguments.of("a drop of pg_trgm first, then another extension",
                "DROP EXTENSION IF EXISTS pg_trgm, hstore;\n",
                "Dump drops pg_trgm together with hstore in the statement on line 1;",
                "database_dump_extensions_mixed"),
            Arguments.of("standard_conforming_strings off", "SET standard_conforming_strings = off;\n",
                "Dump sets standard_conforming_strings otherwise than on, on line 1;",
                "database_dump_strings_not_standard"),
            Arguments.of("standard_conforming_strings off as a string, for the session",
                "SELECT 1;\nSET SESSION standard_conforming_strings TO 'off';\n",
                "Dump sets standard_conforming_strings otherwise than on, on line 2;",
                "database_dump_strings_not_standard"),
            Arguments.of("standard_conforming_strings as a number", "SET standard_conforming_strings = 0;\n",
                "Dump sets standard_conforming_strings otherwise than on, on line 1;",
                "database_dump_strings_not_standard"),
            Arguments.of("standard_conforming_strings through set_config",
                "SELECT pg_catalog.set_config('standard_conforming_strings', 'off', false);\n",
                "Dump sets standard_conforming_strings otherwise than on, on line 1;",
                "database_dump_strings_not_standard"),
            Arguments.of("a statement whose first words come past 64 KiB",
                "SELECT 1;\nCREATE /* " + "x".repeat(70_000) + " */ EXTENSION vector;\n",
                "Dump statement on line 2 runs past 65536 bytes", "database_dump_statement_head_long"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("loadScanRows")
    void aPostgresLoadScanRefusesWhatBreaksItsOneTransaction(String row, String dump, String refused, String key) {
        PsqlInputScan scan = POSTGRES.loadScan();
        assertThat(scan).as("PostgreSQL's load scans its dump").isNotNull();
        byte[] bytes = dump.getBytes(StandardCharsets.UTF_8);
        // Fed in two-byte pieces: a word, a quote or a line split across writes reads the same.
        for (int at = 0; at < bytes.length; at += 2) {
            scan.write(bytes, at, Math.min(2, bytes.length - at));
        }
        RestoreFailure refusal = scan.refusal();
        if (refused == null) {
            assertThat(refusal).as(row).isNull();
        } else {
            assertThat(refusal).as(row).isNotNull();
            assertThat(List.of(refusal.getMessage().startsWith(refused), refusal.words().key()))
                .as(row + ": " + refusal.getMessage()).containsExactly(true, key);
            assertThatThrownBy(() -> POSTGRES.loadInput(new ByteArrayInputStream(bytes)).readAllBytes())
                .as(row + ": a load no first pass read fails on it alike")
                .isInstanceOfSatisfying(RestoreFailure.class, failed -> assertThat(failed.words().key()).isEqualTo(key));
        }
        assertThat(MYSQL.loadScan()).as("MySQL's load has no transaction of its own to break").isNull();
    }

    static Stream<Arguments> blankingRows() {
        return Stream.of(
            Arguments.of("an older pg_dump's --clean statements",
                "DROP EXTENSION IF EXISTS vector;\nCREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;\n"
                    + "COMMENT ON EXTENSION vector IS 'vector data type';\nCREATE TABLE t (v vector(2));\n",
                "CREATE TABLE t (v vector(2));"),
            Arguments.of("another extension runs", "CREATE EXTENSION IF NOT EXISTS hstore;\nCREATE EXTENSION vector;\n",
                "CREATE EXTENSION IF NOT EXISTS hstore;"),
            Arguments.of("an older pg_dump's --clean statements about pg_trgm: its create runs, the rest is blanked",
                "DROP EXTENSION IF EXISTS pg_trgm;\nCREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;\n"
                    + "COMMENT ON EXTENSION pg_trgm IS 'text similarity';\n"
                    + "CREATE INDEX i ON t USING gin (w public.gin_trgm_ops);\n",
                "CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;"
                    + " CREATE INDEX i ON t USING gin (w public.gin_trgm_ops);"),
            Arguments.of("a create of pg_trgm that is no IF NOT EXISTS is blanked",
                "CREATE EXTENSION pg_trgm;\nSELECT 1;\n", "SELECT 1;"),
            Arguments.of("a drop of vector and pg_trgm alone is blanked whole",
                "DROP EXTENSION IF EXISTS vector, pg_trgm;\nSELECT 1;\n", "SELECT 1;"),
            Arguments.of("ALTER, any case, the comment after it kept", "alter extension VECTOR update; -- x\nSELECT 1;\n",
                "-- x SELECT 1;"),
            Arguments.of("a comment inside it goes with it", "-- head\nCREATE /* c */ EXTENSION vector;\nSELECT 1;\n",
                "-- head SELECT 1;"),
            Arguments.of("a string naming it runs", "COMMENT ON TABLE t IS 'CREATE EXTENSION vector;';\n",
                "COMMENT ON TABLE t IS 'CREATE EXTENSION vector;';"),
            Arguments.of("COPY data naming it loads", "COPY t (s) FROM stdin;\nCREATE EXTENSION vector;\n\\.\nSELECT 1;\n",
                "COPY t (s) FROM stdin; CREATE EXTENSION vector; \\. SELECT 1;"),
            Arguments.of("a function body naming it runs",
                "CREATE FUNCTION f() RETURNS int AS $$ CREATE EXTENSION vector; $$ LANGUAGE sql;\n",
                "CREATE FUNCTION f() RETURNS int AS $$ CREATE EXTENSION vector; $$ LANGUAGE sql;"),
            Arguments.of("a name in double quotes is the same extension", "CREATE EXTENSION \"vector\";\nSELECT 1;\n",
                "SELECT 1;"),
            Arguments.of("a quoted name in another case is another extension, so it runs",
                "CREATE EXTENSION \"Vector\";\n", "CREATE EXTENSION \"Vector\";"),
            Arguments.of("a drop of it alone, quoted, with CASCADE", "DROP EXTENSION IF EXISTS \"vector\" CASCADE;\n"
                + "SELECT 1;\n", "SELECT 1;"),
            Arguments.of("a drop of other extensions only runs", "DROP EXTENSION IF EXISTS hstore, citext;\n",
                "DROP EXTENSION IF EXISTS hstore, citext;"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("blankingRows")
    void aPostgresLoadBlanksTheExtensionsHohenheimMakes(String row, String dump, String runs) throws IOException {
        byte[] bytes = dump.getBytes(StandardCharsets.UTF_8);
        // Read two bytes at a time: a word or a statement split across reads blanks the same.
        InputStream trickle = new InputStream() {
            private int at;

            @Override
            public int read() {
                return this.at < bytes.length ? bytes[this.at++] & 0xFF : -1;
            }

            @Override
            public int read(byte[] into, int offset, int length) {
                if (this.at >= bytes.length) {
                    return -1;
                }
                int given = Math.min(Math.min(2, length), bytes.length - this.at);
                System.arraycopy(bytes, this.at, into, offset, given);
                this.at += given;
                return given;
            }
        };
        byte[] loaded;
        try (InputStream in = POSTGRES.loadInput(trickle)) {
            loaded = in.readAllBytes();
        }
        String text = new String(loaded, StandardCharsets.UTF_8);
        assertThat(List.of(loaded.length, text.replaceAll("[^\n]", "").length(),
                text.replaceAll("\\s+", " ").trim()))
            .as(row + ": as many bytes and lines, and what still runs")
            .containsExactly(bytes.length, dump.replaceAll("[^\n]", "").length(), runs);
        assertThat(MYSQL.loadInput(new ByteArrayInputStream(bytes)).readAllBytes())
            .as("MySQL's load reads its dump as it is").isEqualTo(bytes);
    }
}
