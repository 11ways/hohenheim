package be.elevenways.hohenheim.server.database;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Keeps the first bytes of a dump as it streams by, which its engine's own tool signs, and drops the rest.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class DumpHead extends OutputStream {

    /** How much of a dump's start holds its tool's own first lines. */
    public static final int BYTES = 4096;

    /** The four bytes a mongodump archive starts with. */
    private static final String MONGO_MAGIC = "m\u00e2\u0099\u0081";

    private final ByteArrayOutputStream first = new ByteArrayOutputStream(BYTES);

    @Override
    public void write(int one) {
        if (this.first.size() < BYTES) {
            this.first.write(one);
        }
    }

    @Override
    public void write(byte @NonNull [] some, int offset, int length) {
        this.first.write(some, offset, Math.min(length, BYTES - this.first.size()));
    }

    /** @return the engine whose dump this is, by what its tool wrote first; null when none of them wrote it */
    public ManagedDatabase.@Nullable Engine engine() {
        String text = this.first.toString(StandardCharsets.ISO_8859_1);
        if (text.contains("PostgreSQL database dump")) {
            return ManagedDatabase.Engine.POSTGRES;
        }
        if (text.contains("MySQL dump") || text.contains("MariaDB dump")) {
            return ManagedDatabase.Engine.MYSQL;
        }
        if (text.startsWith("REDIS")) {
            return ManagedDatabase.Engine.REDIS;
        }
        return text.startsWith(MONGO_MAGIC) ? ManagedDatabase.Engine.MONGO : null;
    }
}
