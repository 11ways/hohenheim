package be.elevenways.hohenheim.server.recovery;

import be.elevenways.hohenheim.server.database.DumpHead;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * How a dump unpacked by hand is loaded into a database server that is not Hohenheim's.
 *
 * AIDEV-NOTE: a PostgreSQL dump names no extension its database's own user may not make (ManagedDatabase.dumpCommand),
 * so its tables fail on a database without it: {@code type "vector" does not exist}, as the first recovery by hand did
 * (2027-01-02). Hohenheim's own restore makes them first, as the engine's administrator.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class DumpLoads {

    private DumpLoads() {
    }

    /** Says how to load the dump in this file, as its engine's own tools do. */
    static void say(@NonNull Path dump, ArchivedStorages.@NonNull Told told) throws IOException {
        DumpHead head = new DumpHead();
        try (InputStream in = Files.newInputStream(dump)) {
            byte[] first = in.readNBytes(DumpHead.BYTES);
            head.write(first, 0, first.length);
        }
        lines(head.engine(), dump).forEach(told::line);
    }

    static @NonNull List<String> lines(ManagedDatabase.@Nullable Engine engine, @NonNull Path dump) {
        if (engine == null) {
            return List.of("What kind of database it is of could not be read from it.");
        }
        return switch (engine) {
            case POSTGRES -> List.of("It is of a PostgreSQL database. Load it into a new, empty one as the administrator"
                    + " of that PostgreSQL (the user postgres), in this order:",
                "  createdb NAME",
                "  psql -d NAME -c 'CREATE EXTENSION IF NOT EXISTS vector'",
                "  psql -v ON_ERROR_STOP=1 -d NAME -f " + dump,
                "The extension comes first: the dump does not make it, and its tables may use it. A PostgreSQL that does"
                    + " not have it says so; then only a database without a vector column loads there.");
            case MYSQL -> List.of("It is of a MySQL or MariaDB database. Load it into a new, empty one:",
                "  mysqladmin create NAME", "  mysql NAME < " + dump);
            case MONGO -> List.of("It is of a MongoDB database. Load it:", "  mongorestore --archive=" + dump);
            case REDIS -> List.of("It is of a Redis server: put it in that server's data folder as dump.rdb while it"
                + " stands stopped.");
        };
    }
}
