package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.binary.BinaryFormatException;
import be.elevenways.protoblast.common.binary.BinaryReader;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which databases a mongodump archive holds, read from its prelude without reading its data.
 *
 * AIDEV-NOTE: mongorestore loads an archive under the database names the archive carries. A load into ONE managed
 * database must therefore know that name and map it onto the target: restricted to the target's own name, an archive
 * of a database called anything else restores "0 document(s)" and mongorestore still exits 0 (measured 2026-12-04
 * with mongo:7's tools 100.20.1, the day a site's dump made on another server had to go into Merlina).
 *
 * AIDEV-NOTE: the prelude is the magic number, a header document, one document per collection naming its {@code db},
 * then four 0xFF bytes; every number is little-endian (mongo-tools common/archive, read off real archives). Only the
 * element types whose size BSON fixes are stepped over; any other fails closed as unreadable.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MongoArchive {

    /** The first four bytes of every mongodump archive, as the little-endian number they spell. */
    private static final int MAGIC = 0x8199e26d;

    /** What ends the prelude where a document's size would stand. */
    private static final int TERMINATOR = -1;

    /** BSON's own largest document, with the slack the server grants its internal ones. */
    private static final int MAX_DOCUMENT = 16 * 1024 * 1024 + 16 * 1024;

    /** The longest database name MongoDB accepts, in bytes. */
    private static final int MAX_NAME_BYTES = 63;

    /** What MongoDB allows in no database name on any platform, and what a namespace pattern would read as its own. */
    private static final String FORBIDDEN_IN_NAME = "/\\. \"$*<>:|?";

    private static final int BSON_DOUBLE = 0x01;
    private static final int BSON_STRING = 0x02;
    private static final int BSON_DOCUMENT = 0x03;
    private static final int BSON_ARRAY = 0x04;
    private static final int BSON_BOOLEAN = 0x08;
    private static final int BSON_DATE = 0x09;
    private static final int BSON_NULL = 0x0A;
    private static final int BSON_INT32 = 0x10;
    private static final int BSON_INT64 = 0x12;

    private MongoArchive() {
    }

    /**
     * A file that cannot be loaded as a mongodump archive of one database, in the operator's words.
     *
     * @author Jelle De Loecker
     * @since  0.10.0
     */
    static final class Unreadable extends IOException {

        private final transient Microcopy words;

        private Unreadable(@NonNull String message, @NonNull Microcopy words) {
            super(message);
            this.words = words;
        }

        /** @return why, worded for the operator as the reason of {@code database_dump_unusable_detail} */
        @NonNull Microcopy words() {
            return this.words;
        }
    }

    /**
     * @return the names of the databases the archive holds collections of, in archive order; empty for a dump of a
     *         database without collections
     * @throws Unreadable when the file is no mongodump archive, is cut short inside its prelude, or names a database
     *                    no MongoDB accepts
     */
    static @NonNull Set<String> databasesIn(@NonNull Path archive) throws IOException {
        Set<String> databases = new LinkedHashSet<>();
        try (InputStream in = new BufferedInputStream(Files.newInputStream(archive))) {
            if (int32(in) != MAGIC) {
                throw notAnArchive("no mongodump magic number");
            }
            while (true) {
                int size = int32(in);
                if (size == TERMINATOR) {
                    return Collections.unmodifiableSet(databases);
                }
                if (size < Integer.BYTES + 1 || size > MAX_DOCUMENT) {
                    throw notAnArchive("a prelude document of " + size + " bytes");
                }
                byte[] body = in.readNBytes(size - Integer.BYTES);
                if (body.length != size - Integer.BYTES) {
                    throw notAnArchive("cut short inside its prelude");
                }
                String database = databaseOf(new BinaryReader(body));
                if (database != null) {
                    databases.add(requireMappable(database));
                }
            }
        } catch (BinaryFormatException malformed) {
            throw notAnArchive(malformed.getMessage());
        }
    }

    /** @return the {@code db} string of one prelude document, null for the header, which names none */
    private static String databaseOf(@NonNull BinaryReader document) {
        String database = null;
        while (true) {
            int type = document.u8();
            if (type == 0) {
                document.requireEnd();
                return database;
            }
            String key = cstring(document);
            switch (type) {
                case BSON_STRING -> {
                    int length = document.i32();
                    if (length < 1) {
                        throw new BinaryFormatException("A string of " + length + " bytes");
                    }
                    int start = document.skip(length);
                    if ("db".equals(key)) {
                        database = new String(document.array(), start, length - 1, StandardCharsets.UTF_8);
                    }
                }
                case BSON_DOCUMENT, BSON_ARRAY -> {
                    int length = document.i32();
                    if (length < Integer.BYTES + 1) {
                        throw new BinaryFormatException("An embedded document of " + length + " bytes");
                    }
                    document.skip(length - Integer.BYTES);
                }
                case BSON_INT32 -> document.skip(Integer.BYTES);
                case BSON_INT64, BSON_DOUBLE, BSON_DATE -> document.skip(Long.BYTES);
                case BSON_BOOLEAN -> document.skip(1);
                case BSON_NULL -> { }
                default -> throw new BinaryFormatException("An element of type " + type + " in the prelude");
            }
        }
    }

    /** @return the bytes up to the next zero byte as text, the zero stepped over */
    private static @NonNull String cstring(@NonNull BinaryReader document) {
        int start = document.position();
        int length = 0;
        while (document.u8() != 0) {
            length++;
        }
        return new String(document.array(), start, length, StandardCharsets.UTF_8);
    }

    /** @return four bytes as a little-endian number */
    private static int int32(@NonNull InputStream in) throws IOException {
        byte[] four = in.readNBytes(Integer.BYTES);
        if (four.length != Integer.BYTES) {
            throw notAnArchive("cut short inside its prelude");
        }
        return new BinaryReader(four).i32();
    }

    /** @throws Unreadable for a name MongoDB accepts nowhere, which a namespace mapping could not carry either */
    private static @NonNull String requireMappable(@NonNull String database) throws Unreadable {
        boolean plain = !database.isEmpty() && database.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
        for (int at = 0; plain && at < database.length(); at++) {
            char c = database.charAt(at);
            plain = c >= ' ' && FORBIDDEN_IN_NAME.indexOf(c) < 0;
        }
        if (!plain) {
            throw new Unreadable("the archive names a database no MongoDB accepts",
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_mongo_name"));
        }
        return database;
    }

    private static @NonNull Unreadable notAnArchive(String why) {
        return new Unreadable("not a mongodump archive: " + why,
            HohenheimMicrocopy.VIOLATIONS.of("database_dump_not_mongodump"));
    }
}
