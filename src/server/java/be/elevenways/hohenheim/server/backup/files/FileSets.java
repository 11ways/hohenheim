package be.elevenways.hohenheim.server.backup.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.server.io.DurableFiles;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleConsumer;

/**
 * Backups of a folder whose files hardly ever change, in any storage that keeps files: every file is one sealed object,
 * every backup one sealed list naming them, and a run sends only what no earlier list holds.
 *
 * AIDEV-NOTE: what must not go wrong, each a rule here. An object is never overwritten: each sending has a name of its
 * own, so no run can damage what an earlier list names. Names are drawn, never the digest: a bucket's owner would
 * recognise a known file by it. A file is taken as held only when a list or the journal names its object, that object
 * lies there now with its size, and the file has the size and time it had then; anything less is sent again. The list
 * is written last and read back. {@link #sweep} removes only what no list IN THE STORAGE names (never judged by our
 * rows: a Hohenheim put back from an older recovery archive knows fewer), and nothing at all when one list could not be
 * read.
 *
 * AIDEV-NOTE: a file changed with its size AND its time kept is not seen, as with rsync: finding it would read every
 * file every night. The caller holds the owner's turn: two runs, or a run and a sweep, of one owner never overlap.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class FileSets {

    private static final byte[] OBJECT_MAGIC = {'H', 'F', 'O', '1'};
    private static final byte[] LIST_MAGIC = {'H', 'F', 'L', '1'};

    private static final int COPY_BYTES = 128 * 1024;

    /** How many files that would not stand still a refusal names. */
    private static final int NAMED = 5;

    /**
     * What a run made.
     *
     * @param listKey   the list's key, the one name the backup is found by
     * @param listSha   the checksum of the stored list
     * @param files     how many files the backup holds
     * @param bytes     what they hold together
     * @param sent      how many of them this run sent
     * @param sentBytes what those hold together
     * @param gone      the files of the backup before that stand there no longer
     * @param changed   the files of the backup before that hold other bytes now
     */
    public record Made(@NonNull String listKey, @NonNull String listSha, int files, long bytes, int sent,
                       long sentBytes, @NonNull List<String> gone, @NonNull List<String> changed) {
    }

    private final @NonNull StorageAdapter storage;
    private final @NonNull String prefix;
    private final @NonNull BackupKeys keys;

    /** @param prefix the owner's own folder in the storage, without a slash at its end */
    public FileSets(@NonNull StorageAdapter storage, @NonNull String prefix, @NonNull BackupKeys keys) {
        this.storage = storage;
        this.prefix = prefix;
        this.keys = keys;
    }

    private @NonNull String objects() {
        return this.prefix + "/objects/";
    }

    private @NonNull String lists() {
        return this.prefix + "/lists/";
    }

    /** What one run knows and gathers. */
    private static final class Run {
        /** Every object some earlier list or the journal names that lies in the storage now, by its file's path. */
        final Map<String, FileSetList.Entry> known = new HashMap<>();
        final Map<Long, List<FileSetList.Entry>> bySize = new HashMap<>();
        final Map<String, FileSetList.Entry> held = new LinkedHashMap<>();
        /** The files of the last pass that were not what its listing said when they were read. */
        final List<String> unsettled = new ArrayList<>();
        int sent;
        long sentBytes;

        /** @return those of {@link #unsettled} that still stand there: the others went, and a backup owes them nothing */
        @NonNull List<String> restless(@NonNull FileSource source) throws IOException {
            List<String> still = new ArrayList<>();
            for (String path : this.unsettled) {
                try (InputStream in = source.open(path)) {
                    if (in != null) still.add(path);
                }
            }
            return still;
        }

        void learn(FileSetList.@NonNull Entry entry) {
            this.known.put(entry.path(), entry);
            this.bySize.computeIfAbsent(entry.size(), ignored -> new ArrayList<>()).add(entry);
        }
    }

    /**
     * Sends what the storage lacks and writes the list.
     *
     * @param newestList the key of the owner's newest complete backup's list, null for none
     * @param journal    where objects sent are noted, so an interrupted run is taken up again; the caller removes it
     *                   once the backup the list belongs to is complete
     * @param watch      asked before each file is sent, and told how far the run is and what its list is called
     * @throws BackupStorages.Failure in words when a file would not stand still, or the storage fails
     */
    public @NonNull Made send(@NonNull FileSource source, @Nullable String newestList, @NonNull Path journal,
                              @NonNull Watch watch) throws IOException {
        Map<String, Long> there = this.objectSizes();
        Run run = new Run();
        Map<String, FileSetList.Entry> before = newestList == null ? Map.of() : this.readOrNothing(newestList);
        for (FileSetList.Entry entry : before.values()) {
            if (lies(there, entry)) run.learn(entry);
        }
        for (FileSetList.Entry entry : journaled(journal)) {
            if (lies(there, entry)) run.learn(entry);
        }

        // Twice: what changed while the first pass sent (the hours of a first run) is sent again by the second.
        for (int pass = 0; pass < 2; pass++) {
            this.pass(source, run, journal, watch);
        }
        List<String> restless = new ArrayList<>();
        for (FileSource.Found now : source.list()) {
            FileSetList.Entry held = run.held.get(now.path());
            // A file made since the second pass is the next backup's, and gives its folder a new time, which nothing
            // is judged by; a file of this backup that changed since is not held.
            if (held != null && !now.folder() && !held.stillIs(now)) restless.add(now.path());
        }
        restless.addAll(run.restless(source));
        if (!restless.isEmpty()) {
            throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("file_set_changing")
                .withArg("count", restless.size())
                .withArg("files", String.join(", ", restless.subList(0, Math.min(NAMED, restless.size())))));
        }

        List<String> gone = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        for (FileSetList.Entry was : before.values()) {
            if (was.folder()) continue;
            FileSetList.Entry now = run.held.get(was.path());
            if (now == null) {
                gone.add(was.path());
            } else if (!now.sha256().equals(was.sha256())) {
                changed.add(was.path());
            }
        }
        int files = (int) run.held.values().stream().filter(entry -> !entry.folder()).count();
        long bytes = run.held.values().stream().mapToLong(FileSetList.Entry::size).sum();
        String key = this.lists() + Uuids.v7();
        BackupStorages.Sent list = BackupStorages.storeWriting(this.storage, key, 256L * (run.held.size() + 1),
            out -> BackupCipher.encryptDeflatedTo(LIST_MAGIC, out, this.keys,
                plain -> FileSetList.write(run.held.values(), plain)),
            sent -> watch.listed(new Made(key, sent.sha256(), files, bytes, run.sent, run.sentBytes, gone, changed)));
        this.requireStored(key, list.sha256());
        return new Made(key, list.sha256(), files, bytes, run.sent, run.sentBytes, gone, changed);
    }

    /** What a run asks and tells while it sends. */
    public interface Watch {

        /**
         * Asked before each file is sent; it may wait.
         *
         * @throws BackupStorages.Failure to end the run here: what it sent is taken up by the owner's next one
         */
        default void beforeSending() throws IOException {
        }

        /** Told the part of the bytes to send that was sent. */
        void sent(double part);

        /** Told what the list will be called and holds, before it can lie in the storage. */
        void listed(@NonNull Made made) throws IOException;
    }

    private void pass(@NonNull FileSource source, @NonNull Run run, @NonNull Path journal, @NonNull Watch watch)
            throws IOException {
        List<FileSource.Found> found = source.list();
        Set<String> paths = new HashSet<>();
        List<FileSource.Found> open = new ArrayList<>();
        long all = 0;
        for (FileSource.Found file : found) {
            paths.add(file.path());
            if (file.folder()) {
                // Its owner and mode are what is kept of it; what lies in it is its files' matter.
                run.held.put(file.path(), FileSetList.Entry.ofFolder(file));
                continue;
            }
            FileSetList.Entry held = run.held.get(file.path());
            if (held != null && held.stillIs(file)) continue;
            FileSetList.Entry known = run.known.get(file.path());
            if (known != null && known.stillIs(file)) {
                run.held.put(file.path(), known.foundAs(file));
                continue;
            }
            run.held.remove(file.path());
            open.add(file);
            all += file.size();
        }
        run.held.keySet().retainAll(paths);
        run.unsettled.clear();
        if (open.isEmpty()) return;
        long[] done = new long[1];
        long toSend = all;
        Set<String> missed = new HashSet<>();
        open.forEach(file -> missed.add(file.path()));
        source.read(open, (file, bytes) -> {
            missed.remove(file.path());
            FileSetList.Entry entry = this.hold(bytes, source.rereads(), file, run, watch);
            if (entry == null) {
                run.unsettled.add(file.path());
            } else {
                run.held.put(file.path(), entry);
                run.learn(entry);
                note(journal, entry);
            }
            done[0] += file.size();
            watch.sent(toSend == 0 ? 1 : (double) done[0] / toSend);
        });
        run.unsettled.addAll(missed);
    }

    /** Has the storage hold one file: an object of the same bytes there already, else a new one, read back. */
    private FileSetList.@Nullable Entry hold(FileSource.@NonNull Bytes bytes, boolean rereads,
                                             FileSource.@NonNull Found file, @NonNull Run run, @NonNull Watch watch)
            throws IOException {
        List<FileSetList.Entry> alike = rereads ? run.bySize.getOrDefault(file.size(), List.of()) : List.of();
        if (!alike.isEmpty()) {
            // Renamed, copied, or only touched: its digest says so, and nothing is sent.
            Read read = read(bytes, OutputStream.nullOutputStream());
            if (read == null || read.size() != file.size()) return null;
            for (FileSetList.Entry entry : alike) {
                if (entry.sha256().equals(read.sha256())) return entry.foundAs(file);
            }
        }
        watch.beforeSending();
        String name = Uuids.v7().toString();
        Read[] read = new Read[1];
        BackupStorages.Sent sent;
        try {
            sent = BackupStorages.storeWriting(this.storage, this.objects() + name, file.size(),
                out -> BackupCipher.encryptTo(OBJECT_MAGIC, out, this.keys, plain -> {
                    read[0] = read(bytes, plain);
                    if (read[0] == null || read[0].size() != file.size()) throw new Moved();
                }), ignored -> { });
        } catch (Moved changedOrGone) {
            // Nothing lies under the name: the object was never ended.
            return null;
        }
        this.requireStored(this.objects() + name, sent.sha256());
        run.sent++;
        run.sentBytes += file.size();
        return new FileSetList.Entry(file.path(), file.size(), file.modified(), read[0].sha256(), name, sent.size(),
            file.access());
    }

    /** The file is no longer what the listing said: looked at again by the next pass. */
    private static final class Moved extends IOException {
        Moved() {
            super("The file changed or went while it was read");
        }
    }

    private record Read(@NonNull String sha256, long size) {
    }

    private static @Nullable Read read(FileSource.@NonNull Bytes bytes, @NonNull OutputStream out) throws IOException {
        try (InputStream in = bytes.open()) {
            if (in == null) return null;
            MessageDigest sha = DigestAlgorithm.SHA_256.digest();
            byte[] buffer = new byte[COPY_BYTES];
            long size = 0;
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                sha.update(buffer, 0, read);
                out.write(buffer, 0, read);
                size += read;
            }
            return new Read(HexFormat.of().formatHex(sha.digest()), size);
        }
    }

    /** @throws BackupStorages.Failure when what lies under the key is not what was sent; it is removed first */
    private void requireStored(@NonNull String key, @NonNull String sha256) throws IOException {
        if (BackupStorages.storedSha256(this.storage, key).equals(sha256)) return;
        BackupStorages.delete(this.storage, key);
        throw new BackupStorages.Failure(HohenheimMicrocopy.INSTANCE.of("back_up_not_whole"));
    }

    // -- reading ------------------------------------------------------------------------------------------------------

    /**
     * @return the files of a backup by their paths
     * @throws IOException when its list could not be read whole
     */
    public @NonNull Map<String, FileSetList.Entry> read(@NonNull String listKey) throws IOException {
        try (InputStream in = BackupCipher.decryptingInflated(LIST_MAGIC, BackupStorages.open(this.storage, listKey),
                listKey, this.keys)) {
            return FileSetList.read(in);
        } catch (StorageException failed) {
            throw new IOException(failed.getMessage(), failed);
        }
    }

    /** The newest list as what is known; one that cannot be read makes nothing known, so every file is sent. */
    private @NonNull Map<String, FileSetList.Entry> readOrNothing(@NonNull String listKey) {
        try {
            return this.read(listKey);
        } catch (IOException unread) {
            Blast.log("FILE SETS: the list before could not be read, every file is sent again -", unread.getMessage());
            return Map.of();
        }
    }

    /**
     * Establishes, before a restore changes anything, that every file it needs lies in the storage.
     *
     * @throws BackupStorages.Failure naming the first that does not
     */
    public void requireThere(@NonNull Iterable<FileSetList.Entry> entries) throws IOException {
        Map<String, Long> there = this.objectSizes();
        for (FileSetList.Entry entry : entries) {
            if (!lies(there, entry)) {
                throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("file_set_object_missing")
                    .withArg("file", entry.path()));
            }
        }
    }

    /** @return the plain bytes of a file; a stream that ends well was the sealed object whole */
    public @NonNull InputStream open(FileSetList.@NonNull Entry entry) throws IOException {
        String key = this.objects() + entry.object();
        return BackupCipher.decrypting(OBJECT_MAGIC, BackupStorages.open(this.storage, key), key, this.keys);
    }

    private static boolean lies(@NonNull Map<String, Long> there, FileSetList.@NonNull Entry entry) {
        if (entry.folder()) return true;
        Long size = there.get(entry.object());
        return size != null && size == entry.stored();
    }

    private @NonNull Map<String, Long> objectSizes() throws IOException {
        Map<String, Long> sizes = new HashMap<>();
        try {
            for (StoredObject object : this.storage.objects(this.objects())) {
                sizes.put(object.key().substring(this.objects().length()), object.size());
            }
        } catch (StorageException failed) {
            throw new BackupStorages.Failure(BackupStorages.unavailable());
        }
        return sizes;
    }

    // -- the end of old backups ---------------------------------------------------------------------------------------

    /**
     * Removes every object no list in the storage names.
     *
     * @return null when it did, else why nothing was removed
     */
    public @Nullable Microcopy sweep() {
        try {
            Set<String> named = new HashSet<>();
            for (String list : BackupStorages.list(this.storage, this.lists())) {
                for (FileSetList.Entry entry : this.read(list).values()) named.add(entry.object());
            }
            for (String object : this.objectSizes().keySet()) {
                if (!named.contains(object)) BackupStorages.delete(this.storage, this.objects() + object);
            }
            return null;
        } catch (IOException unread) {
            Blast.log("FILE SETS: nothing more is removed under", this.prefix, "now -", unread.getMessage());
            return HohenheimMicrocopy.VIOLATIONS.of("file_set_not_swept");
        }
    }

    // -- the journal of a run that has no list yet --------------------------------------------------------------------

    private static void note(@NonNull Path journal, FileSetList.@NonNull Entry entry) throws IOException {
        if (!Files.exists(journal)) {
            Files.createDirectories(journal.getParent());
            Files.createFile(journal);
            // It names a site's files, which its visitors may not all know of.
            DurableFiles.restrictToOwner(journal);
        }
        Files.writeString(journal, entry.line(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    }

    private static @NonNull List<FileSetList.Entry> journaled(@NonNull Path journal) throws IOException {
        List<FileSetList.Entry> entries = new ArrayList<>();
        if (!Files.exists(journal)) return entries;
        for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
            try {
                entries.add(FileSetList.Entry.of(line));
            } catch (IOException | RuntimeException cutOff) {
                // The line a killed run was writing: its file is sent again.
                break;
            }
        }
        return entries;
    }
}
