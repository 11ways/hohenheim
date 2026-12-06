package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a dump says about the databases it holds is read from its head alone: the header scan that refuses a text dump
 * creating or connecting to a database of its own stops at the first table or data, never mistakes a data row for a
 * statement and holds no unbounded line; an archive's databases are read from its prelude.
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
}
