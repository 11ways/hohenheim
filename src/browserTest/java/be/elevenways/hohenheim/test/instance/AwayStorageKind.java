package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.instance.InstanceBackups;
import java.util.stream.Stream;
import java.nio.file.Files;
import java.io.UncheckedIOException;
import java.io.IOException;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyScope;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StorageFact;
import be.elevenways.zenit.server.storage.StorageKind;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * A storage that stops answering when a test says so, as a NAS behind a proxy that restarts: a folder, reached as a
 * storage elsewhere is, so a backup sends its archive to it and reads it back.
 *
 * AIDEV-NOTE: every unanswered call moves the clock on, so the minutes a backup waits for its storage pass at once.
 *
 * @author Jelle De Loecker
 * @since  0.12.0
 */
final class AwayStorageKind implements StorageKind<StorageAdapter> {

    static final Identifier ID = HohenheimIds.id("storage_test_away");

    private static final Duration PER_CALL = Duration.ofSeconds(50);

    private final Schema schema = new Schema();

    /** How often it was sent an object. */
    int puts;

    /** How many finished archives lay in the work folder when a sending ended. */
    long archivesStaged;

    /** How many reads go unanswered before it answers again. */
    int unansweredReads;

    /** Whether it goes away once the next object landed. */
    boolean leavesAfterPut;

    /** Whether it refuses the next object after it landed, and is away from then on. */
    boolean refusesPut;

    boolean away;

    AwayStorageKind() {
        this.schema.addField(StringField.builder().name("folder").label(Microcopy.literal("Folder")).required().build());
    }

    @Override
    public @NonNull Identifier typeId() {
        return ID;
    }

    @Override
    public @NonNull MicrocopyScope labelScope() {
        return StorageKinds.COPY;
    }

    @Override
    public @NonNull String getDisplayName() {
        return "Away";
    }

    @Override
    public @NonNull Microcopy getDescription() {
        return Microcopy.literal("A folder that goes away.");
    }

    @Override
    public int position() {
        return 51;
    }

    @Override
    public @NonNull Schema getSchema() {
        return this.schema;
    }

    @Override
    public @NonNull List<URI> addresses(@NonNull Map<String, Object> settings) {
        return List.of();
    }

    @Override
    public @NonNull List<StorageFact> facts(@NonNull Map<String, Object> settings) {
        return List.of();
    }

    @Override
    public @NonNull StorageAdapter open(@NonNull String name, @NonNull Map<String, Object> settings,
                                        @NonNull OutboundUrlGuard guard) {
        return new Away(new LocalDiskStorageAdapter(Path.of((String) settings.get("folder"))));
    }

    /** The folder, asked only while it is there. */
    private final class Away implements StorageAdapter {

        private final LocalDiskStorageAdapter folder;

        Away(@NonNull LocalDiskStorageAdapter folder) {
            this.folder = folder;
        }

        private @NonNull LocalDiskStorageAdapter there(@NonNull String key) {
            if (away) {
                Now.setOffset(Now.offset().plus(PER_CALL));
                throw new StorageException(StorageException.Kind.UNAVAILABLE, key, "CONNECT failed");
            }
            return this.folder;
        }

        @Override
        public @NonNull StoredObject put(@NonNull String key, @NonNull InputStream data, @NonNull PutOptions options) {
            LocalDiskStorageAdapter there = this.there(key);
            puts++;
            StoredObject stored = there.put(key, data, options);
            try (Stream<Path> staged = Files.walk(InstanceBackups.stagingRoot())) {
                archivesStaged += staged.filter(file -> file.toString().endsWith(".hib")).count();
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
            away = leavesAfterPut || refusesPut;
            leavesAfterPut = false;
            if (refusesPut) {
                refusesPut = false;
                throw new StorageException(StorageException.Kind.IO, key, "answered 403");
            }
            return stored;
        }

        @Override
        public @NonNull InputStream get(@NonNull String key) {
            if (unansweredReads > 0) {
                unansweredReads--;
                throw new StorageException(StorageException.Kind.UNAVAILABLE, key, "CONNECT failed");
            }
            return this.there(key).get(key);
        }

        @Override
        public @Nullable StoredObject stat(@NonNull String key) {
            return this.there(key).stat(key);
        }

        @Override
        public boolean exists(@NonNull String key) {
            return this.there(key).exists(key);
        }

        @Override
        public void delete(@NonNull String key) {
            this.there(key).delete(key);
        }

        @Override
        public @NonNull StorageCheck check() {
            return this.there("").check();
        }

        @Override
        public @NonNull List<String> list(@NonNull String keyPrefix) {
            return this.there(keyPrefix).list(keyPrefix);
        }
    }
}
