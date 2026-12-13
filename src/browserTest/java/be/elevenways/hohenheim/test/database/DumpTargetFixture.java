package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContentLock;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DumpForm;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.EngineOutOfMemory;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.RestoreFailure;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * A filesystem backup target in a temporary directory, named by the {@code database.backup_target} setting while the
 * fixture is open; closing it removes the dumps written to it, the target and the directory, and restores the setting.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DumpTargetFixture implements AutoCloseable {

    /** The start of every scripted dump's SQL text; the dump's number and {@code ");\n"} follow it. */
    public static final String DUMP_SQL = "CREATE TABLE things (x integer);\nINSERT INTO things VALUES (";

    /**
     * Real mongodump 100.20.1 output (mongo:7, 2026-12-04): {@code one-database.archive} (srcdb, two collections), the
     * same gzipped by mongodump, {@code whole-server.archive} (admin, second, srcdb, target) and
     * {@code no-collections.archive}.
     */
    public static final Path MONGO_ARCHIVES = Path.of("src/browserTest/resources/mongo-archives");

    /** The rows a {@code bulky} database's dump inserts, about a megabyte of SQL text a real dump resembles. */
    public static final int BULKY_ROWS = 20_000;

    /** The last line of every {@code bulky} database's dump. */
    public static final String BULKY_LAST_LINE = "INSERT INTO orders VALUES (" + BULKY_ROWS
        + ", 'customer-" + BULKY_ROWS + "@example.com', 'Order " + BULKY_ROWS + " paid by bank transfer');\n";

    private final @NonNull Path root;
    private final int targetId;
    private final @NonNull String name;
    private final String previous;

    private DumpTargetFixture(@NonNull Path root, int targetId, @NonNull String name, String previous) {
        this.root = root;
        this.targetId = targetId;
        this.name = name;
        this.previous = previous;
    }

    /** Creates the target and points the dump setting at it. */
    public static @NonNull DumpTargetFixture install(@NonNull String name) throws IOException {
        Path root = Files.createTempDirectory("hohenheim-dump-target");
        Row row = Models.get(BackupTargetModel.class).createEmptyRow();
        row.set(BackupTargetModel.NAME, name);
        row.set(BackupTargetModel.KIND, "hohenheim:filesystem");
        row.set(BackupTargetModel.SETTINGS, new LinkedHashMap<>(Map.of("path", root.toString())));
        Models.get(BackupTargetModel.class).save(row);
        String previous = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_TARGET);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET, name);
        return new DumpTargetFixture(root, row.get(BackupTargetModel.ID), name, previous);
    }

    /** @return the target's directory */
    public @NonNull Path root() {
        return this.root;
    }

    /** @return the target's name */
    public @NonNull String name() {
        return this.name;
    }

    /** @return the target's record id, which its dumps name */
    public int targetId() {
        return this.targetId;
    }

    /** @return the committed file of a dump's key on this target */
    public @NonNull Path artifactOf(@NonNull Row dump) {
        return this.root.resolve(String.valueOf((Object) dump.get(DatabaseDumpModel.REMOTE_KEY)));
    }

    /**
     * Reads a stored dump as a restore reads it: verified whole into a staging directory of its own, then streamed;
     * the directory goes with it.
     *
     * @return the dump's plain text
     */
    public static @NonNull String restoredText(@NonNull Row dump) throws IOException {
        Path work = DatabaseBackups.stagingDirectory("fixture-read-");
        try (InputStream in = DatabaseBackups.openVerified(dump, work).open()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            FileTrees.deleteQuietly(work);
        }
    }

    /**
     * A bare managed-database record (no engine behind it), for a dump lane whose dump is scripted.
     *
     * @return the saved row
     */
    public static @NonNull Row databaseRow(@NonNull String name, @NonNull String engine) {
        DatabaseModel databases = Models.get(DatabaseModel.class);
        Row row = databases.createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, engine);
        row.set(DatabaseModel.DB_USER, "appuser");
        row.set(DatabaseModel.DB_PASSWORD, "s3cret");
        row.set(DatabaseModel.DB_NAME, "appdb");
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        row.set(DatabaseModel.HOST_ID, HostModel.localHostId());
        databases.save(row);
        return row;
    }

    /**
     * A dump lane whose engine is a script: every dump is a distinct, recognisable SQL text, a database whose name
     * starts with {@code broken} fails its dump, and one whose name starts with {@code bulky} dumps
     * {@link #BULKY_ROWS} order rows after it.
     */
    public static @NonNull Scripted scriptedDumps(@NonNull AtomicInteger counter) {
        return new Scripted(counter);
    }

    /**
     * The scripted engine: dumps and loads refuse to run outside the database's content lock, a load records what it
     * loaded and what its staging held while it loaded, and the name prefixes {@code halfway} and {@code stuck} fail a
     * load, {@code starved} a load whose engine is killed for memory, {@code unprovisionable} a provision (after its
     * record exists) and {@code stuck} a destroy.
     */
    public static final class Scripted extends DatabaseService {

        private final @NonNull AtomicInteger counter;
        private final List<String> loaded = new ArrayList<>();
        private final List<List<String>> loadStaging = new ArrayList<>();
        private final List<Staged> staged = new CopyOnWriteArrayList<>();
        private volatile @Nullable Park park;
        @Nullable ScriptedDumpDocker restoreClient;

        private Scripted(@NonNull AtomicInteger counter) {
            this.counter = counter;
        }

        /** @return each load, as {@code "<database>: <content>"}, in order */
        public @NonNull List<String> loaded() {
            return List.copyOf(this.loaded);
        }

        /**
         * @return per load of a stored dump, the files of its staging directory while it loaded, each as
         *         {@code "<name> <permissions>"}; a load of a plain file records nothing here
         */
        public @NonNull List<List<String>> loadStaging() {
            return List.copyOf(this.loadStaging);
        }

        /**
         * Holds every following dump inside its content lock: it signals {@code reached}, then waits for
         * {@code release} (at most 30 seconds) before it writes.
         */
        public void parkDumps(@NonNull CountDownLatch reached, @NonNull CountDownLatch release) {
            this.park = new Park(reached, release);
        }

        @Override
        public Path backupToFile(Row database, Path directory, String baseName,
                                 InstanceOperationLock.@NonNull Contention contention, @NonNull DumpForm form)
                throws IOException {
            String name = requireLocked(database);
            if (restoreClient != null) {
                Path archive = directory.resolve(baseName + ".archive" + form.suffix());
                new ManagedDatabase(restoreClient).backupToFile("db-" + name, ManagedDatabase.Engine.MONGO,
                    database.get(DatabaseModel.DB_USER), "fixture", database.get(DatabaseModel.DB_NAME), archive,
                    ManagedDatabase.DumpBound.ROOM, form);
                return archive;
            }
            Park parked = this.park;
            if (parked != null) {
                parked.reached().countDown();
                try {
                    parked.release().await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("the parked dump was interrupted", interrupted);
                }
            }
            if (name.startsWith("broken")) {
                throw new IOException("pg_dump exited 1: fixture-secret");
            }
            if (name.startsWith("ended")) {
                // The engine went away under the dump (recreated while it ran): its tool ended saying nothing.
                throw new ManagedDatabase.DumpEnded("hohenheim-fixture-instance-32", 128);
            }
            Files.createDirectories(directory);
            Path dump = directory.resolve(baseName + ".sql" + form.suffix());
            StringBuilder sql = new StringBuilder(DUMP_SQL + this.counter.incrementAndGet() + ");\n");
            if (name.startsWith("bulky")) {
                for (int row = 1; row <= BULKY_ROWS; row++) {
                    sql.append("INSERT INTO orders VALUES (").append(row).append(", 'customer-").append(row)
                        .append("@example.com', 'Order ").append(row).append(" paid by bank transfer');\n");
                }
            }
            // The engine's bytes through the service's own file write: the form a backup asks for, its cap and room.
            form.writeFile(dump, name, ManagedDatabase.DumpBound.ROOM,
                plain -> plain.write(sql.toString().getBytes(StandardCharsets.UTF_8)));
            try (Stream<Path> files = Files.list(directory)) {
                this.staged.add(new Staged(directory, files.map(file -> file.getFileName().toString()).sorted()
                    .toList()));
            }
            return dump;
        }

        /** @return every dump's directory with the files in it once the dump was written, in order */
        public @NonNull List<Staged> staged() {
            return List.copyOf(this.staged);
        }

        @Override
        public @NonNull String restoreFromFile(Row database, DumpSource source,
                                               InstanceOperationLock.@NonNull Contention contention)
                throws IOException {
            String name = requireLocked(database);
            if (restoreClient != null) {
                return new ManagedDatabase(restoreClient).restoreFromFile("db-" + name,
                    Objects.requireNonNull(ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE))),
                    database.get(DatabaseModel.DB_USER), "fixture", database.get(DatabaseModel.DB_NAME), source, null);
            }
            if (source instanceof DumpSource.Sealed sealed) {
                Path staging = sealed.artifact().getParent();
                try (Stream<Path> files = Files.list(staging)) {
                    this.loadStaging.add(files.map(file -> file.getFileName() + " " + permissions(file)).sorted()
                        .toList());
                }
            }
            if (name.startsWith("halfwaypg")) {
                throw RestoreFailure.clientExit(name, ManagedDatabase.Engine.POSTGRES, name.equals("halfwaypg") ? 3 : 2);
            }
            if (name.startsWith("halfway") || name.startsWith("stuck")) {
                throw new IOException("psql exited 3: ERROR: fixture-secret");
            }
            if (name.startsWith("starved")) {
                // What the daemon says of a container the kernel killed for memory: exit 137 and OOMKilled.
                throw Objects.requireNonNull(EngineOutOfMemory.of(name, 137, Map.of("State",
                    Map.of("OOMKilled", true), "HostConfig", Map.of("Memory", STARVED_CAP_BYTES))));
            }
            if (source.size() > LOADED_TEXT_MAX_BYTES) {
                // A dump sized for a memory judgement: read whole, recorded by its size.
                long read;
                try (InputStream in = source.open()) {
                    read = in.transferTo(OutputStream.nullOutputStream());
                }
                if (read != source.size()) {
                    throw new IOException("the load was told " + source.size() + " bytes and read " + read);
                }
                this.loaded.add(name + ": " + read + " bytes");
                return "";
            }
            String content;
            try (InputStream in = source.open()) {
                content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (content.getBytes(StandardCharsets.UTF_8).length != source.size()) {
                throw new IOException("the load was told " + source.size() + " bytes and read another number");
            }
            this.loaded.add(name + ": " + content);
            return name.startsWith("talking") ? CLIENT_SAID : "";
        }

        /** The largest load recorded by its text; a larger one, a dump sized for a memory judgement, by its size. */
        private static final long LOADED_TEXT_MAX_BYTES = 64L << 20;

        private static String permissions(Path file) {
            try {
                return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
            } catch (IOException gone) {
                return "gone";
            }
        }

        /** What the scripted client of a database named "talking..." ends its load with. */
        public static final String CLIENT_SAID = "NOTICE: fixture-secret";

        /** The memory limit the scripted engine of a database named "starved..." was killed at. */
        public static final long STARVED_CAP_BYTES = 512L << 20;

        @Override
        public ManagedDatabase.Connection provisionInserted(@NonNull Row created) throws IOException {
            if (String.valueOf((Object) created.get(DatabaseModel.NAME)).startsWith("unprovisionable")) {
                throw new IOException("provision failed: no engine could start");
            }
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(created.get(DatabaseModel.ID)))
                .assign(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE).updateAll();
            return null;
        }

        @Override
        public void destroyById(int recordId, boolean removeData) throws IOException {
            Row database = Models.get(DatabaseModel.class).findById(recordId);
            if (database != null && String.valueOf((Object) database.get(DatabaseModel.NAME)).startsWith("stuck")) {
                throw new IOException("the daemon did not answer: fixture-secret");
            }
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(recordId));
        }

        private static String requireLocked(Row database) throws IOException {
            String name = database.get(DatabaseModel.NAME);
            if (!DatabaseContentLock.isHeldHere(database.get(DatabaseModel.ID))) {
                throw new IOException("a dump or restore of " + name + " ran outside its content lock");
            }
            return name;
        }

        /** A parked dump's two latches. */
        private record Park(@NonNull CountDownLatch reached, @NonNull CountDownLatch release) {
        }
    }

    @Override
    public void close() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_TARGET,
            this.previous == null ? "" : this.previous);
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.TARGET_ID.eq(this.targetId)).delete();
        Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(this.targetId)).delete();
        FileTrees.deleteQuietly(this.root);
    }

    /**
     * One scripted dump's directory and the files in it once it was written.
     *
     * @param files their names, sorted
     */
    public record Staged(@NonNull Path directory, @NonNull List<String> files) {
    }
}
