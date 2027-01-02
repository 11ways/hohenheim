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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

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
 * AIDEV-NOTE: every small file stays an object of its own, several sent at once ({@link SeveralFiles}), and is never
 * packed with others. A pack would save questions to the storage, but one file of it could only be restored by reading
 * into a sealed pack, and a pack holding one file that is still kept would keep all the others or have to be written
 * anew. What a killed run had in flight lies there unnoted: sent again by the next run, removed by a sweep.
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

    /** What stands between an owner's folder and the name of a list of its files. */
    public static final String LISTS = "/lists/";

    private static final int COPY_BYTES = 128 * 1024;

    /** About what sealing adds to a small file: where its buffer starts, never a bound. */
    private static final int SEAL_BYTES = 512;

    /** The largest file worked on beside others, held in memory whole; a larger one is sent as it is read, alone. */
    private static final int SMALL_BYTES = 4 << 20;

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
     * @param gone      the files of the backup before that stand there no longer, those its watch counts
     * @param changed   the files of the backup before that hold other bytes now, those its watch counts
     * @param before    how many files the backup before held, those its watch counts; null where there was none, or its
     *                  list could not be read: what changed or went since is then not known, never none
     * @param came      how many files this backup holds that the one before did not, those its watch counts
     */
    public record Made(@NonNull String listKey, @NonNull String listSha, int files, long bytes, int sent,
                       long sentBytes, @NonNull List<String> gone, @NonNull List<String> changed,
                       @Nullable Integer before, int came) {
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

    /** @return the owner's folder a list's key lies in, as the constructor takes it */
    public static @NonNull String prefixOf(@NonNull String listKey) {
        int lists = listKey.lastIndexOf(LISTS);
        if (lists < 0) {
            throw new IllegalStateException(listKey + " is no list of files");
        }
        return listKey.substring(0, lists);
    }

    private @NonNull String objects() {
        return this.prefix + "/objects/";
    }

    private @NonNull String lists() {
        return this.prefix + LISTS;
    }

    /** What one run knows and gathers. */
    private static final class Run {
        /** Every object some earlier list or the journal names that lies in the storage now, by its file's path. */
        final Map<String, FileSetList.Entry> known = new HashMap<>();
        final Set<Long> sizes = new HashSet<>();
        /** The same by digest, asked by the threads that send. */
        final Map<String, FileSetList.Entry> bySha = new ConcurrentHashMap<>();
        /** What a thread is sending now, by digest: a second file of the same bytes waits for it. */
        final Map<String, CompletableFuture<FileSetList.Entry>> sending = new ConcurrentHashMap<>();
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
            if (entry.folder()) return;
            this.sizes.add(entry.size());
            this.bySha.put(entry.sha256(), entry);
            this.sending.remove(entry.sha256());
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
        Run run = new Run();
        Map<String, FileSetList.Entry> known = newestList == null ? null : this.readOrNothing(newestList);
        Map<String, FileSetList.Entry> before = known == null ? Map.of() : known;
        this.learnWhatLies(run, before.values(), journaled(journal));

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
        int counted = 0;
        for (FileSetList.Entry was : before.values()) {
            if (was.folder() || !watch.counts(was.path())) continue;
            counted++;
            FileSetList.Entry now = run.held.get(was.path());
            if (now == null) {
                gone.add(was.path());
            } else if (!now.sha256().equals(was.sha256())) {
                changed.add(was.path());
            }
        }
        int files = (int) run.held.values().stream().filter(entry -> !entry.folder()).count();
        long bytes = run.held.values().stream().mapToLong(FileSetList.Entry::size).sum();
        Integer earlier = known == null ? null : (Integer) counted;
        int came = (int) run.held.values().stream().filter(entry -> !entry.folder()
            && !before.containsKey(entry.path()) && watch.counts(entry.path())).count();
        String key = this.lists() + Uuids.v7();
        BackupStorages.Sent list = BackupStorages.storeWriting(this.storage, key, 256L * (run.held.size() + 1),
            out -> BackupCipher.encryptDeflatedTo(LIST_MAGIC, out, this.keys,
                plain -> FileSetList.write(run.held.values(), plain)),
            sent -> watch.listed(new Made(key, sent.sha256(), files, bytes, run.sent, run.sentBytes, gone, changed,
                earlier, came)));
        this.requireStored(key, list.sha256());
        return new Made(key, list.sha256(), files, bytes, run.sent, run.sentBytes, gone, changed, earlier, came);
    }

    /** Knows of the files of the list before and of the journal those whose object lies in the storage now. */
    private void learnWhatLies(@NonNull Run run, @NonNull Collection<FileSetList.Entry> before,
                               @NonNull Collection<FileSetList.Entry> noted) throws IOException {
        Map<String, Long> there = this.objectSizes();
        for (Collection<FileSetList.Entry> entries : List.of(before, noted)) {
            for (FileSetList.Entry entry : entries) {
                if (lies(there, entry)) run.learn(entry);
            }
        }
    }

    /** What a run asks and tells while it sends, always on the run's own thread. */
    public interface Watch {

        /**
         * Asked before each file is sent; it may wait, while the small files asked for before it are sent on.
         *
         * @throws BackupStorages.Failure to end the run here: what it sent is taken up by the owner's next one
         */
        default void beforeSending() throws IOException {
        }

        /** @return whether it counts that this file came, changed or went: false for one the owner expects to */
        default boolean counts(@NonNull String path) {
            return true;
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
        try (SeveralFiles<Held> several = SeveralFiles.asTheyCome()) {
            source.read(open, (file, bytes) -> {
                missed.remove(file.path());
                SeveralFiles.Taker<Held> taker = held -> {
                    if (held == null) {
                        run.unsettled.add(file.path());
                    } else {
                        run.held.put(file.path(), held.entry());
                        run.learn(held.entry());
                        note(journal, held.entry());
                        if (held.sent()) {
                            run.sent++;
                            run.sentBytes += file.size();
                        }
                    }
                    done[0] += file.size();
                    watch.sent(toSend == 0 ? 1 : (double) done[0] / toSend);
                };
                if (file.size() > SMALL_BYTES) {
                    several.finish();
                    taker.take(this.holdLarge(bytes, source.rereads(), file, run, watch));
                    return;
                }
                watch.beforeSending();
                // Bytes that are read once go by with the source's stream: taken here, before it goes on.
                byte[] plain = source.rereads() ? null : whole(bytes, file);
                several.hand(file.size(), () -> this.holdSmall(source.rereads() ? whole(bytes, file) : plain, file, run),
                    taker);
            });
            several.finish();
        }
        run.unsettled.addAll(missed);
    }

    /** A file the storage holds, and whether it was sent for it. */
    private record Held(FileSetList.@NonNull Entry entry, boolean sent) {
    }

    /** @return the file's bytes, null when it is no longer what the listing said */
    private static byte @Nullable [] whole(FileSource.@NonNull Bytes bytes, FileSource.@NonNull Found file)
            throws IOException {
        try (InputStream in = bytes.open()) {
            byte[] plain = in == null ? null : in.readNBytes((int) file.size() + 1);
            return plain == null || plain.length != file.size() ? null : plain;
        }
    }

    /**
     * Has the storage hold one small file: an object of the same bytes there already or being sent by another thread,
     * else a new one, read back.
     *
     * @param plain its bytes, null when it is no longer what the listing said
     */
    private @Nullable Held holdSmall(byte @Nullable [] plain, FileSource.@NonNull Found file, @NonNull Run run)
            throws IOException {
        if (plain == null) return null;
        String sha256 = DigestAlgorithm.SHA_256.hex(plain);
        CompletableFuture<FileSetList.Entry> mine = new CompletableFuture<>();
        CompletableFuture<FileSetList.Entry> other = run.sending.putIfAbsent(sha256, mine);
        if (other != null) {
            return new Held(SeveralFiles.resultOf(other).foundAs(file), false);
        }
        try {
            // Asked once the digest is claimed: a file that was just sent is known before its claim is let go.
            FileSetList.Entry known = run.bySha.get(sha256);
            if (known != null) {
                mine.complete(known);
                return new Held(known.foundAs(file), false);
            }
            ByteArrayOutputStream sealed = new ByteArrayOutputStream(plain.length + SEAL_BYTES);
            BackupCipher.encryptTo(OBJECT_MAGIC, sealed, this.keys, out -> out.write(plain));
            byte[] object = sealed.toByteArray();
            String name = Uuids.v7().toString();
            BackupStorages.store(this.storage, this.objects() + name, object);
            this.requireStored(this.objects() + name, DigestAlgorithm.SHA_256.hex(object));
            FileSetList.Entry entry = new FileSetList.Entry(file.path(), file.size(), file.modified(), sha256, name,
                object.length, file.access());
            mine.complete(entry);
            return new Held(entry, true);
        } catch (IOException | RuntimeException | Error failed) {
            mine.completeExceptionally(failed);
            throw failed;
        }
    }

    /** {@link #holdSmall} of a file sent as it is read, on the run's own thread while no other is worked on. */
    private @Nullable Held holdLarge(FileSource.@NonNull Bytes bytes, boolean rereads, FileSource.@NonNull Found file,
                                     @NonNull Run run, @NonNull Watch watch) throws IOException {
        if (rereads && run.sizes.contains(file.size())) {
            // Renamed, copied, or only touched: its digest says so, and nothing is sent.
            Read read = read(bytes, OutputStream.nullOutputStream());
            if (read == null || read.size() != file.size()) return null;
            FileSetList.Entry known = run.bySha.get(read.sha256());
            if (known != null) return new Held(known.foundAs(file), false);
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
        return new Held(new FileSetList.Entry(file.path(), file.size(), file.modified(), read[0].sha256(), name,
            sent.size(), file.access()), true);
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

    /** The newest list as what is known; null for one that cannot be read, so every file is sent. */
    private @Nullable Map<String, FileSetList.Entry> readOrNothing(@NonNull String listKey) {
        try {
            return this.read(listKey);
        } catch (IOException unread) {
            Blast.log("FILE SETS: the list before could not be read, every file is sent again -", unread.getMessage());
            return null;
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

    /** Takes one file of {@link #openEach}. */
    @FunctionalInterface
    public interface Reader {

        /** @param plain the file's bytes, none for a folder; closed by who hands it */
        void read(FileSetList.@NonNull Entry entry, @NonNull InputStream plain) throws IOException;
    }

    /**
     * {@link #open} of every entry, one after the other in the order given; small files are fetched several at once
     * ahead of the reader.
     */
    public void openEach(@NonNull Iterable<FileSetList.Entry> entries, @NonNull Reader reader) throws IOException {
        try (SeveralFiles<byte[]> several = SeveralFiles.inOrder()) {
            for (FileSetList.Entry entry : entries) {
                if (entry.size() > SMALL_BYTES) {
                    several.finish();
                    try (InputStream plain = this.open(entry)) {
                        reader.read(entry, plain);
                    }
                    continue;
                }
                several.hand(entry.size(), () -> {
                    if (entry.folder()) return new byte[0];
                    try (InputStream plain = this.open(entry)) {
                        return plain.readAllBytes();
                    }
                }, plain -> reader.read(entry, new ByteArrayInputStream(plain)));
            }
            several.finish();
        }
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
            List<String> unnamed = new ArrayList<>();
            for (String object : this.objectSizes().keySet()) {
                if (!named.contains(object)) unnamed.add(this.objects() + object);
            }
            BackupStorages.deleteAll(this.storage, unnamed);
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
        // Ends the line a killed run was writing: this run's first note never goes on in it.
        Files.writeString(journal, "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
            if (line.isEmpty()) continue;
            try {
                entries.add(FileSetList.Entry.of(line));
            } catch (IOException | RuntimeException cutOff) {
                // The line a killed run was writing: its file is sent again. What later runs noted stands after it.
                Blast.log("FILE SETS: a cut-off note in", journal, "is passed over");
            }
        }
        return entries;
    }
}
