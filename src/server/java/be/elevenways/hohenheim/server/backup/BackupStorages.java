package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageProblem;
import be.elevenways.hohenheim.server.util.CountingOutputStream;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.server.io.ContainedPaths;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.CommonStorageProblem;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoragePatience;
import be.elevenways.zenit.server.storage.StorageRoom;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.server.storage.StorageReadings;
import be.elevenways.zenit.server.storage.StorageProblem;
import be.elevenways.zenit.storage.s3.server.S3MountProblem;
import be.elevenways.zenit.storage.sftp.server.SftpStorageProblem;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * How a backup reaches the storage its record names, and what a backup asks of any storage beyond the adapter's own
 * calls: a check before it spends anything, a durable put, a download to a local file, a removal that tidies its
 * namespace, and a listing without what an interrupted upload of the old targets left behind.
 *
 * AIDEV-NOTE: every backup (dumps, app backups, the recovery archive) takes its storage from here, opened by the
 * storage layer through the record's kind ({@link HohenheimStorages}); a name a settings-declared mount holds is
 * refused, never resolved to that mount, so a record can never send its backups somewhere else. Failures reach the
 * callers as {@link IOException}, the contract their settling of a failed row reads.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BackupStorages {

    /**
     * What a key's object is written under until it is complete and read back: an archive a backup writes in place on
     * a folder storage ({@link #partialFile}), and what an SSH target's interrupted upload left beside its key. Such a
     * name is never a committed backup: no listing counts it, and every removal of its key removes it too.
     */
    public static final String PARTIAL_SUFFIX = ".part";

    /**
     * How long a file is sent anew from its first byte after its storage stopped answering.
     *
     * AIDEV-NOTE: counted from the start of the sending and shorter than {@link StoragePatience#LIMIT}: a long sending
     * that broke off is never begun again (S3 already asked for that whole time with the broken part alone), a short
     * one that met a restart is.
     */
    private static final Retry SEND_ANEW = StoragePatience.RETRY.within(Duration.ofMinutes(2));

    /** The threads a storage reads an archive on while it is still being written. */
    private static final JobRunner SENDS = JobRunner.createProcessGlobal("backup-send");

    /** What is written of an archive before its storage took it: enough that neither waits for the other's every step. */
    private static final int SEND_BUFFER_BYTES = 1 << 20;

    /**
     * The length told of an archive whose data nobody could count. A storage sizes its parts by it (S3), so it is what
     * keeps a large one within the most parts an upload may have, never a bound.
     */
    public static final long UNCOUNTED_LENGTH = 64L << 30;

    private BackupStorages() {}

    /** A storage refusal carrying only its public category, never an adapter exception or endpoint. */
    public static final class Failure extends IOException {
        private final transient Microcopy words;
        private final boolean lasting;
        private final boolean unanswered;

        public Failure(@NonNull Microcopy words) {
            this(words, false, false);
        }

        private Failure(@NonNull Microcopy words, boolean lasting, boolean unanswered) {
            super(HohenheimViolations.textOf(words));
            this.words = words;
            this.lasting = lasting;
            this.unanswered = unanswered;
        }

        /** @return whether the storage stopped answering, so what it was asked may have happened or not */
        public static boolean unanswered(@NonNull Throwable failure) {
            return AsyncFailures.first(failure, Failure.class, told -> told.unanswered) != null;
        }

        /** @return the refusal of work whose storage nobody set, or whose set one is gone */
        public static @NonNull Failure notSet(@NonNull Microcopy words) {
            return new Failure(words, true, false);
        }

        public @NonNull Microcopy words() {
            return words;
        }

        /** @return whether it stays so until somebody changes what is set, so asking again answers the same */
        public boolean lasting() {
            return lasting;
        }
    }

    public static @NonNull Microcopy unavailable() {
        return HohenheimMicrocopy.VIOLATIONS.of("backup_storage_unavailable");
    }

    /**
     * The refusal of a call the storage failed. What the storage said goes to this server's log alone: the refusal is
     * kept on records and shown to whoever may read them, so it names the public category and carries no cause.
     *
     * AIDEV-NOTE: without this line nobody could learn why a backup failed: a NAS answered 500 to the last step of two
     * backups of one night, and the record, the log and the message said "check the connection" (2026-12-26).
     *
     * @param doing what was asked of the storage, the key with it
     */
    private static @NonNull Failure storageFailed(@NonNull String doing, @NonNull Exception cause) {
        StringBuilder said = new StringBuilder();
        for (Throwable link = cause; link != null; link = link.getCause()) {
            String line = String.valueOf(link.getMessage());
            // A wrapper repeats its cause's words more often than not.
            if (said.indexOf(line) < 0) {
                said.append(said.isEmpty() ? "" : "; ").append(link.getClass().getSimpleName()).append(": ")
                    .append(line);
            }
        }
        Blast.log("BACKUP: a storage could not", doing, "-", said);
        return new Failure(unavailable(), false, StorageException.unanswered(cause));
    }

    /** A receipt must match a shipped diagnosis in full, including its scope, fallback and absence of arguments. */
    public static @Nullable Microcopy knownProblem(@Nullable Microcopy words) {
        if (words == null) return null;
        if (unavailable().equals(words)) return unavailable();
        for (StorageProblem[] family : List.of(CommonStorageProblem.values(), SftpStorageProblem.values(),
                S3MountProblem.values(), BorgStorageProblem.values())) {
            for (StorageProblem problem : family) {
                Microcopy copy = problem.copy();
                if (copy.equals(words)) return copy;
            }
        }
        return null;
    }

    /**
     * @return the storage the record with this id declares
     * @throws Violations {@code backup_target_missing} when no record has the id, or as {@link #of} refuses
     */
    public static @NonNull StorageAdapter forTarget(@Nullable Integer targetId) {
        Row row = targetId == null ? null : Models.get(BackupTargetModel.class).findById(targetId);
        if (row == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_missing"));
        }
        return of(row);
    }

    /**
     * @return the storage the record declares, opened through its kind
     * @throws Violations {@code backup_target_name_taken} when a mount of this server's settings holds its name, the
     *         refusal of an SSH-era record's host gate (asked again at every resolution), {@code
     *         backup_target_area_away} for a folder on a storage area that is not there (AreaStorages: never opened,
     *         so nothing lands beneath its empty mount point), {@code backup_target_keeps_no_files} for a storage
     *         whose kind keeps no files (a Borg repository: none of today's backups can go there), or {@code
     *         backup_target_invalid} naming why the storage cannot be opened
     */
    public static @NonNull StorageAdapter of(@NonNull Row row) {
        String name = String.valueOf((Object) row.get(BackupTargetModel.NAME));
        if (Storages.has(name)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_name_taken").withArg("name", name));
        }
        StorageKindInfo kind;
        try {
            kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(row));
        } catch (IllegalArgumentException unreadable) {
            kind = null;
        }
        if (kind != null && !kind.keepsFiles()) {
            // By the kind's fact, never its name: a dump, an app's backup and the recovery archive are each one file
            // under a key, which such a storage does not keep.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_keeps_no_files")
                .withArg("name", name).withArg("kind", kind.getLabel()));
        }
        // Its own refusal first, as it is: the storage layer would only say the name declares nothing. A storage on an
        // area whose drive is away is closed here, before the storage layer opens (and makes) its folder.
        try {
            HohenheimStorages.declarationOf(row);
            AreaStorages.requireThere(row);
        } catch (Violations refused) {
            throw refused;
        } catch (RuntimeException unreadable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_invalid")
                .withArg("name", name).withArg("reason", unavailable()));
        }
        try {
            return Storages.get(name);
        } catch (Violations refused) {
            throw refused;
        } catch (RuntimeException unusable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_invalid")
                .withArg("name", name)
                .withArg("reason", unavailable()));
        }
    }

    /**
     * Checks the storage can be reached and written now, before a backup spends any downtime or disk on it; what it
     * found is what the storages list says of it next ({@link StorageReadings}).
     *
     * @throws IOException carrying the check's problem category when it cannot
     */
    public static void requireUsable(@NonNull StorageAdapter storage) throws IOException {
        StorageCheck check;
        try {
            check = StorageReadings.check(storage);
        } catch (RuntimeException failed) {
            throw storageFailed("be checked", failed);
        }
        if (!check.isUsable()) {
            throw new Failure(Objects.requireNonNull(check.problem()).copy());
        }
    }

    /**
     * Stores a local file under the key so it survives a power loss once this returns; nothing is under the key
     * until every byte landed. A storage that does not answer is asked again for some minutes
     * ({@link StoragePatience}); one that takes an object in parts is sent the broken part alone (S3).
     *
     * @throws IOException when the file cannot be read or the storage fails; {@link Failure#unanswered} when whether it
     *                     holds the file is not known
     */
    public static void store(@NonNull StorageAdapter storage, @NonNull String key, @NonNull Path file)
            throws IOException {
        try {
            PutOptions options = PutOptions.builder().contentLength(Files.size(file)).durable().build();
            SEND_ANEW.run(() -> storage.put(key, file, options));
        } catch (RuntimeException failed) {
            throw storageFailed("store " + key, failed);
        }
    }

    /** {@link #store} of an object that is small enough to be held whole. */
    public static void store(@NonNull StorageAdapter storage, @NonNull String key, byte @NonNull [] bytes)
            throws IOException {
        PutOptions options = PutOptions.builder().contentLength(bytes.length).durable().build();
        try {
            SEND_ANEW.run(() -> storage.put(key, new ByteArrayInputStream(bytes), options));
        } catch (RuntimeException failed) {
            throw storageFailed("store " + key, failed);
        }
    }

    /** Writes one whole object; called again from its first byte when it is sent anew. */
    @FunctionalInterface
    public interface Writing {

        void writeTo(@NonNull OutputStream out) throws IOException;
    }

    /** What an object was once all of it was written. */
    public record Sent(@NonNull String sha256, long size) {}

    /** What is done with an object written whole, before anything of it is under its key. */
    @FunctionalInterface
    public interface BeforeCommit {

        void written(@NonNull Sent sent) throws IOException;
    }

    /**
     * {@link #store} of an object made while it is sent, no copy of it on this server: nothing is under the key until
     * every byte landed, a storage that does not answer is asked again as there, and one sent anew is made anew.
     *
     * AIDEV-NOTE: the storage reads on a thread of its own and the writing stays on the caller's, which holds the
     * app's claim and its identity. The storage finds the object's end only after {@code beforeCommit} returned, and
     * every adapter commits only past that end, so what a caller records there (the checksum) is on its row before
     * the key can name anything.
     *
     * @param expectedBytes about how long the object will be: what a storage sizes its parts by, never checked
     * @param beforeCommit  may refuse the object still, by throwing
     * @throws IOException what the writing or {@code beforeCommit} threw, as it is; or a {@link Failure} as
     *                     {@link #store} throws it
     */
    public static @NonNull Sent storeWriting(@NonNull StorageAdapter storage, @NonNull String key, long expectedBytes,
                                             @NonNull Writing writing, @NonNull BeforeCommit beforeCommit)
            throws IOException {
        PutOptions options = PutOptions.builder().contentLength(expectedBytes).durable().build();
        try {
            return SEND_ANEW.run(() -> sendOnce(storage, key, options, writing, beforeCommit));
        } catch (StorageException failed) {
            throw storageFailed("store " + key, failed);
        }
    }

    /** One sending of {@link #storeWriting}; whichever of the two sides failed first is the failure thrown. */
    private static @NonNull Sent sendOnce(@NonNull StorageAdapter storage, @NonNull String key,
                                          @NonNull PutOptions options, @NonNull Writing writing,
                                          @NonNull BeforeCommit beforeCommit) throws IOException {
        SendingPipe pipe = new SendingPipe(SEND_BUFFER_BYTES);
        CompletableFuture<Void> put = new CompletableFuture<>();
        SENDS.startBlockingThread(() -> {
            try {
                storage.put(key, pipe.source(), options);
                put.complete(null);
            } catch (Throwable failed) {
                put.completeExceptionally(failed);
            } finally {
                pipe.readerEnded();
            }
        });
        Sent sent;
        try {
            MessageDigest sha = DigestAlgorithm.SHA_256.digest();
            CountingOutputStream counted = new CountingOutputStream(new DigestOutputStream(pipe.sink(), sha));
            writing.writeTo(counted);
            counted.flush();
            sent = new Sent(HexFormat.of().formatHex(sha.digest()), counted.count());
            beforeCommit.written(sent);
        } catch (IOException | RuntimeException | Error unwritten) {
            // Only a storage that ended by itself ends before the writing does: its own failure is the reason then.
            boolean storageEnded = put.isDone();
            pipe.fail(unwritten);
            StorageException refused = ended(put, key);
            if (storageEnded && refused != null) {
                refused.addSuppressed(unwritten);
                throw refused;
            }
            throw unwritten;
        }
        pipe.finish();
        StorageException refused = ended(put, key);
        if (refused != null) {
            throw refused;
        }
        return sent;
    }

    /** Waits until the storage ended with an object, stored or given up; @return why it did not store it, or null */
    private static @Nullable StorageException ended(@NonNull CompletableFuture<Void> put, @NonNull String key) {
        try {
            put.join();
            return null;
        } catch (CompletionException failed) {
            return failed.getCause() instanceof StorageException told ? told
                : new StorageException(StorageException.Kind.IO, key, "Failed to store '" + key + "': "
                    + failed.getCause(), failed.getCause());
        }
    }

    /**
     * The checksum of what the storage holds under the key, read back to its end although it stops answering for a
     * while meanwhile.
     *
     * @throws IOException when the key is absent or the storage fails; {@link Failure#unanswered} when it could not be
     *                     read, which says nothing of what it holds
     */
    public static @NonNull String storedSha256(@NonNull StorageAdapter storage, @NonNull String key)
            throws IOException {
        try {
            return storage.storedSha256(key);
        } catch (RuntimeException failed) {
            throw storageFailed("read back " + key, failed);
        }
    }

    /** @throws IOException when the storage fails; an absent key answers false */
    public static boolean exists(@NonNull StorageAdapter storage, @NonNull String key) throws IOException {
        try {
            return storage.exists(key);
        } catch (RuntimeException failed) {
            throw storageFailed("tell whether it holds " + key, failed);
        }
    }

    /**
     * Downloads what the key holds into a local file, replacing it.
     *
     * @throws IOException when the key is absent or the storage or the local disk fails
     */
    public static void retrieve(@NonNull StorageAdapter storage, @NonNull String key, @NonNull Path destination)
            throws IOException {
        try (InputStream in = open(storage, key)) {
            Files.copy(in, destination, StandardCopyOption.REPLACE_EXISTING);
        } catch (Failure told) {
            throw told;
        } catch (IOException | RuntimeException failed) {
            throw storageFailed("send " + key, failed);
        }
    }

    /**
     * What the key holds, as a stream its caller reads and closes, for a read that keeps no copy of it.
     *
     * @throws IOException when the key is absent or the storage fails
     */
    public static @NonNull InputStream open(@NonNull StorageAdapter storage, @NonNull String key) throws IOException {
        try {
            return storage.getPatiently(key);
        } catch (RuntimeException failed) {
            throw storageFailed("open " + key, failed);
        }
    }

    /**
     * @return the file the key is on this server, for a storage keeping its objects in a folder here
     *         (StorageAdapter#localPath); empty for any other
     * @throws IOException when the key is absent or the storage fails
     */
    public static @NonNull Optional<Path> localFile(@NonNull StorageAdapter storage, @NonNull String key)
            throws IOException {
        try {
            return storage.localPath(key);
        } catch (RuntimeException failed) {
            throw storageFailed("tell the file of " + key, failed);
        }
    }

    /**
     * Every committed key under a prefix, in no defined order; the staged names an interrupted upload of the old
     * folder and SSH targets left are not keys and never listed, so retention never counts them.
     *
     * @throws IOException when the storage fails
     */
    public static @NonNull List<String> list(@NonNull StorageAdapter storage, @NonNull String prefix)
            throws IOException {
        List<String> keys;
        try {
            keys = storage.list(prefix);
        } catch (RuntimeException failed) {
            throw storageFailed("list " + prefix, failed);
        }
        List<String> committed = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (!key.endsWith(PARTIAL_SUFFIX) && !AtomicFiles.isStaged(Path.of(key))) {
                committed.add(key);
            }
        }
        return committed;
    }

    /**
     * Makes sure nothing is under the key (absent is success), then removes the folders above it that this left empty:
     * all below the key's first segment, a controller's own folder on a shared storage, never another's.
     *
     * @throws IOException when the storage fails
     */
    public static void delete(@NonNull StorageAdapter storage, @NonNull String key) throws IOException {
        try {
            storage.deleteIfExists(key);
            storage.deleteIfExists(key + PARTIAL_SUFFIX);
            removeEmptyAbove(storage, key);
        } catch (RuntimeException failed) {
            throw storageFailed("delete " + key, failed);
        }
    }

    /**
     * {@link #delete} of many objects of one folder, none of which was ever written under a partial name; what was
     * removed before a failure stays removed.
     *
     * @throws IOException when the storage fails
     */
    public static void deleteAll(@NonNull StorageAdapter storage, @NonNull List<String> keys) throws IOException {
        if (keys.isEmpty()) return;
        try {
            storage.deleteAll(keys);
            removeEmptyAbove(storage, keys.getFirst());
        } catch (RuntimeException failed) {
            throw storageFailed("delete " + keys.size() + " objects like " + keys.getFirst(), failed);
        }
    }

    /**
     * AIDEV-NOTE: from the key up, and no further than the first folder that still holds something. Removing an empty
     * folder walks all below it, so asked of the controller's whole folder each time, one removal listed every object
     * of every backup: a second each beside 20,000 files (2026-12-31).
     */
    private static void removeEmptyAbove(@NonNull StorageAdapter storage, @NonNull String key) {
        for (int slash = key.lastIndexOf('/'); slash > 0; slash = key.lastIndexOf('/', slash - 1)) {
            String folder = key.substring(0, slash);
            storage.deleteFolder(folder);
            if (storage.folderExists(folder)) return;
        }
    }

    /**
     * @return the file a backup writes the object of {@code key} in, in place on a folder storage of this machine
     *         kept in {@code folder} (AreaStorages.folderOf), under its partial name: the place the storage keeps that
     *         name in ({@link ContainedPaths}, as the folder storage resolves every key)
     * @throws IllegalArgumentException for a key that would leave the folder
     */
    public static @NonNull Path partialFile(@NonNull Path folder, @NonNull String key) {
        Path file = ContainedPaths.resolve(folder, key + PARTIAL_SUFFIX);
        if (file == null) {
            throw new IllegalArgumentException("Storage key '" + key + "' resolves outside its folder");
        }
        return file;
    }

    /**
     * Commits an object a backup wrote in place ({@link #partialFile}) under its key: its bytes forced to the disk,
     * then renamed by the storage itself, so nothing is under the key until every byte landed.
     *
     * @throws IOException when the file cannot be forced or the storage fails the rename
     */
    public static void commitPartial(@NonNull StorageAdapter storage, @NonNull Path written, @NonNull String key)
            throws IOException {
        try (FileChannel channel = FileChannel.open(written, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try {
            storage.move(key + PARTIAL_SUFFIX, key);
        } catch (RuntimeException failed) {
            throw storageFailed("commit " + key, failed);
        }
    }

    /**
     * @return the bytes the storage can still take, empty when it cannot tell (an S3 store): a caller then judges
     *         nothing rather than a number standing for unknown
     * @throws IOException when the storage can tell but the read fails
     */
    public static @NonNull Optional<Long> freeBytes(@NonNull StorageAdapter storage) throws IOException {
        try {
            return StorageReadings.room(storage).map(StorageRoom::freeBytes);
        } catch (RuntimeException failed) {
            throw storageFailed("tell its free space", failed);
        }
    }
}
