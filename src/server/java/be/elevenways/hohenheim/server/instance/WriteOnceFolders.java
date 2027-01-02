package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.SendingPipe;
import be.elevenways.hohenheim.server.backup.files.FileSetList;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.backup.files.FileSource;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.StorageAdapter;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.DoubleConsumer;

/**
 * The folders of an app whose files never change once written ({@link InstanceVolumeModel#WRITE_ONCE}): each backup of
 * the app sends their new files alone and names the list of all of them in its archive, so archive and list are one
 * backup: complete together, restored together and removed together.
 *
 * AIDEV-NOTE: the archive's folders are held at their instant FIRST and these are listed after it, so a file the app's
 * data names at that instant, written before it, is in the list. What did change or went is told on the backup, its
 * run and an alert, and stays restorable from the backups before for as long as one is kept.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class WriteOnceFolders {

    private static final int PIPE_BYTES = 1 << 20;
    private static final int LISTING_MOST_BYTES = 1 << 30;
    private static final int NAMED = 5;

    /**
     * How much is very much for an app that deletes files of its own: one in this many of the files the backup before
     * held, less those that came since.
     *
     * AIDEV-NOTE: a content store lets go of a few files a night, and one that packs its files puts one new file in the
     * place of each, by the thousand in one night: counted by what came in return that is nothing lost. A quarter that
     * nothing replaced is what a lost drive, an empty mount or a broken app looks like. Counted in files, never bytes,
     * as the packed form of a file is a fraction of its size.
     */
    private static final int MUCH_PART = 4;

    /** Fewer files than this are never very much, unless they were all of them. */
    private static final int MUCH_LEAST = 10;

    private WriteOnceFolders() {
    }

    /**
     * One folder as a backup sent it; what may change or go in it is in no count ({@link InsideFolders#mayDiffer}).
     *
     * @param since the list of the backup before it was compared with, null for a first backup
     */
    public record Sent(@NonNull Row volume, FileSets.@NonNull Made made, @Nullable String since) {

        @NonNull Map<String, Object> summary() {
            Map<String, Object> said = new LinkedHashMap<>();
            said.put("name", this.volume.get(InstanceVolumeModel.NAME));
            said.put("key", this.made.listKey());
            said.put("files", this.made.files());
            said.put("bytes", this.made.bytes());
            said.put("sent", this.made.sent());
            said.put("sent_bytes", this.made.sentBytes());
            if (this.made.before() != null) {
                said.put("gone", this.made.gone().size());
                said.put("changed", this.made.changed().size());
            }
            return said;
        }

        /** @return whether so much went with nothing in its place that it is no ordinary deleting (MUCH_PART) */
        private boolean muchGone() {
            int before = Objects.requireNonNullElse(this.made.before(), 0);
            int lost = this.made.gone().size() - this.made.came();
            return lost > 0 && (lost == before || lost >= MUCH_LEAST && (long) lost * MUCH_PART >= before);
        }

        private @NonNull Microcopy words(@NonNull String key, @NonNull List<String> files) {
            return HohenheimMicrocopy.VIOLATIONS.of(key)
                .withArg("name", String.valueOf((Object) this.volume.get(InstanceVolumeModel.NAME)))
                .withArg("changed", this.made.changed().size()).withArg("gone", this.made.gone().size())
                .withArg("before", this.made.before())
                .withArg("files", String.join(", ", files.subList(0, Math.min(NAMED, files.size()))));
        }

        /** Says on the run what changed or went since the backup before, and alerts where nothing should have. */
        private void tell(int instanceId) {
            if (this.made.before() == null && this.since != null) {
                OperationTold.tell(this.words("volume_write_once_not_compared", List.of()));
                return;
            }
            List<String> changed = this.made.changed();
            List<String> gone = this.made.gone();
            if (changed.isEmpty() && gone.isEmpty()) return;
            if (!InsideFolders.of(this.volume).appDeletes()) {
                List<String> names = new ArrayList<>(changed);
                names.addAll(gone);
                alert(instanceId, "write_once_differs_subject", this.words("volume_write_once_differs", names));
                return;
            }
            boolean much = this.muchGone();
            List<Microcopy> wrong = new ArrayList<>();
            if (!changed.isEmpty()) wrong.add(this.words("volume_write_once_changed", changed));
            if (much) wrong.add(this.words("volume_write_once_much_gone", gone));
            if (!wrong.isEmpty()) {
                alert(instanceId, changed.isEmpty() ? "write_once_much_gone_subject" : "write_once_differs_subject",
                    wrong.size() == 1 ? wrong.getFirst() : Microcopy.sentences(wrong));
            }
            if (!much && !gone.isEmpty()) OperationTold.tell(this.words("volume_write_once_gone", gone));
        }
    }

    /** @return why the app cannot move to another server, null when it has no folder whose files never change */
    public static @Nullable Microcopy moveRefusal(@NonNull Row app) {
        return refusal(app, "volume_write_once_move");
    }

    /** @return the refusal of an act that carries no such folder, naming the app and its folders; null without one */
    public static @Nullable Microcopy refusal(@NonNull Row app, @NonNull String words) {
        List<Row> folders = InstanceVolumes.writeOnceFor(app.get(InstanceModel.ID));
        return folders.isEmpty() ? null : HohenheimMicrocopy.VIOLATIONS.of(words)
            .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME)))
            .withArg("folders", String.join(", ", folders.stream()
                .map(folder -> String.valueOf((Object) folder.get(InstanceVolumeModel.NAME))).toList()));
    }

    /** Tells of each folder a backup sent what changed or went in it since the backup before. */
    static void tell(int instanceId, @NonNull List<Sent> folders) {
        folders.forEach(folder -> folder.tell(instanceId));
    }

    /** Tells the run and the operators of a folder's files that changed or went and should not have. */
    private static void alert(int instanceId, @NonNull String subject, @NonNull Microcopy differs) {
        OperationTold.tell(differs);
        Alerts.trySend(NotificationEvents.WRITE_ONCE_DIFFERS, Alerts.about(InstanceModel.MODEL_ID, instanceId),
            HohenheimMicrocopy.ALERT.of(subject), differs);
    }

    /** @return per folder whose files never change what a backup holds of it, and what changed or went before it */
    public static @NonNull List<Microcopy> heldWords(@NonNull Row backup) {
        List<Microcopy> said = new ArrayList<>();
        for (Map<String, Object> folder : InstanceBackupModel.writeOnceOf(backup)) {
            if (!(folder.get("files") instanceof Number files)) continue;
            if (!(folder.get("sent") instanceof Number sent)) {
                // One found in its storage (FoundBackups): what it sent is written down nowhere.
                said.add(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_write_once_found")
                    .withArg("name", String.valueOf(folder.get("name"))).withArg("files", files));
                continue;
            }
            // Nothing to compare with, or it could not be read: not said to be none.
            boolean compared = folder.get("gone") instanceof Number && folder.get("changed") instanceof Number;
            Microcopy words = HohenheimMicrocopy.INSTANCE_BACKUP.of(compared ? "backup_write_once"
                    : "backup_write_once_not_compared").withArg("name", String.valueOf(folder.get("name")))
                .withArg("files", files).withArg("sent", sent);
            said.add(!compared ? words : words.withArg("gone", (Number) folder.get("gone"))
                .withArg("changed", (Number) folder.get("changed")));
        }
        return said;
    }

    // -- backing up ---------------------------------------------------------------------------------------------------

    /**
     * Sends each such folder's new files; the lists are complete in the storage when this returns.
     *
     * @param backup the app's backup, whose summary names each list before it can lie in the storage
     * @param stops  asked before each file: throws to end the backup
     */
    static void send(@NonNull Run run, @NonNull StorageAdapter storage, @NonNull Row backup, @NonNull Stops stops,
                     @NonNull DoubleConsumer progress) throws IOException {
        List<Sent> sent = run.sent;
        for (Row volume : run.folders) {
            InsideFolders inside = InsideFolders.of(volume);
            int volumeId = volume.get(InstanceVolumeModel.ID);
            String name = volume.get(InstanceVolumeModel.NAME);
            run.hold(prefixOf(volumeId));
            Path journal = InstanceBackups.stagingRoot().resolve("file-sets").resolve("volume-" + volumeId + "-"
                + Objects.requireNonNullElse((Object) backup.get(InstanceBackupModel.TARGET_ID), "storage"));
            run.journals.add(journal);
            FileSets sets = new FileSets(storage, prefixOf(volumeId), keys());
            String since = newestList(backup, name, prefixOf(volumeId));
            sent.add(new Sent(volume, sets.send(new Folder(volume), since, journal,
                new FileSets.Watch() {
                    @Override
                    public void beforeSending() throws IOException {
                        stops.check();
                    }
                    @Override
                    public boolean counts(@NonNull String path) {
                        return !inside.mayDiffer(path);
                    }


                    @Override
                    public void sent(double part) {
                        progress.accept(part);
                    }

                    @Override
                    public void listed(FileSets.@NonNull Made made) {
                        List<Map<String, Object>> all = new ArrayList<>(sent.stream().map(Sent::summary).toList());
                        all.add(new Sent(volume, made, since).summary());
                        Map<String, Object> summary = new LinkedHashMap<>(InstanceBackupModel.summaryOf(backup));
                        summary.put(InstanceBackupModel.SUMMARY_WRITE_ONCE, all);
                        backup.set(InstanceBackupModel.SUMMARY, summary);
                        Models.get(InstanceBackupModel.class).saveWritten(backup);
                    }
                }), since));
        }
    }

    /**
     * How many backups send to and restores read from a prefix now, -1 while a removal runs there: what a backup sent
     * and no list names yet, or a restore still has to read, is never removed.
     */
    private static final Map<String, Integer> HELD = new HashMap<>();

    /** Uses a prefix, waiting for a removal that runs there. */
    private static void use(@NonNull String prefix) throws IOException {
        synchronized (HELD) {
            while (HELD.getOrDefault(prefix, 0) < 0) {
                try {
                    HELD.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while waiting for a removal");
                }
            }
            HELD.merge(prefix, 1, Integer::sum);
        }
    }

    private static void letGo(@NonNull List<String> prefixes) {
        synchronized (HELD) {
            for (String prefix : prefixes) HELD.computeIfPresent(prefix, (key, users) -> users > 1 ? users - 1 : null);
            prefixes.clear();
        }
    }

    /**
     * One backup's sending of these folders, open until its archive is complete: until then a failure keeps the notes
     * of what was sent, and no removal of older backups takes it for unnamed.
     */
    static final class Run implements AutoCloseable {

        private final @NonNull List<Row> folders;
        private final List<Sent> sent = new ArrayList<>();
        private final List<Path> journals = new ArrayList<>();
        private final List<String> prefixes = new ArrayList<>();

        Run(@NonNull List<Row> folders) {
            this.folders = folders;
        }

        @NonNull List<Sent> sent() {
            return this.sent;
        }

        private void hold(@NonNull String prefix) throws IOException {
            use(prefix);
            this.prefixes.add(prefix);
        }

        /** The archive naming the lists is complete: the notes of what was sent are needed no longer. */
        void complete() throws IOException {
            for (Path journal : this.journals) Files.deleteIfExists(journal);
            this.close();
        }

        @Override
        public void close() {
            letGo(this.prefixes);
        }
    }

    /** Removes the lists of a backup that failed; the files it sent stay for the next one, which finds them noted. */
    static void drop(@NonNull Row backup, @NonNull StorageAdapter storage) {
        try {
            for (Map<String, Object> folder : InstanceBackupModel.writeOnceOf(backup)) {
                BackupStorages.delete(storage, String.valueOf(folder.get("key")));
            }
        } catch (IOException | RuntimeException kept) {
            Blast.log("BACKUP: a list of a failed backup could not be removed -", kept.getMessage());
        }
    }

    /** Asked before each file is sent. */
    @FunctionalInterface
    interface Stops {

        void check() throws IOException;
    }

    /** @return the folders as the archive's manifest names them */
    static @NonNull List<BackupManifest.WriteOnceEntry> entriesOf(@NonNull List<Sent> sent) {
        return sent.stream().map(folder -> new BackupManifest.WriteOnceEntry(InstanceBackups.declarationOf(
            folder.volume()), folder.made().listKey(), folder.made().listSha(), folder.made().files(),
            folder.made().bytes())).toList();
    }

    /** @return the list of the folder's newest complete backup in the same storage, null for none */
    private static @Nullable String newestList(@NonNull Row backup, @NonNull String name, @NonNull String prefix) {
        Integer target = backup.get(InstanceBackupModel.TARGET_ID);
        for (Row before : Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(backup.get(InstanceBackupModel.INSTANCE_ID)))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE))
                .where(target == null ? InstanceBackupModel.TARGET_ID.isNull() : InstanceBackupModel.TARGET_ID.eq(target))
                .orderBy(InstanceBackupModel.CREATED_AT, SortOrder.DESC)
                .orderBy(InstanceBackupModel.ID, SortOrder.DESC).all()) {
            for (Map<String, Object> folder : InstanceBackupModel.writeOnceOf(before)) {
                String key = String.valueOf(folder.get("key"));
                if (name.equals(folder.get("name")) && key.startsWith(prefix + FileSets.LISTS)) return key;
            }
        }
        return null;
    }

    /**
     * Removes the lists of a backup that is no more, and every file no list left names. A storage that does not answer
     * keeps both, said in the log: the archive naming them is gone already.
     */
    static void forget(@NonNull Row backup, @Nullable StorageAdapter given) {
        List<Map<String, Object>> folders = InstanceBackupModel.writeOnceOf(backup);
        if (folders.isEmpty()) return;
        try {
            StorageAdapter storage = given != null ? given
                : BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID));
            for (Map<String, Object> folder : folders) {
                String key = String.valueOf(folder.get("key"));
                String prefix = FileSets.prefixOf(key);
                BackupStorages.delete(storage, key);
                synchronized (HELD) {
                    // In use: the removal after the next backup finds the rest.
                    if (HELD.putIfAbsent(prefix, -1) != null) continue;
                }
                try {
                    new FileSets(storage, prefix, keys()).sweep();
                } finally {
                    synchronized (HELD) {
                        HELD.remove(prefix);
                        HELD.notifyAll();
                    }
                }
            }
        } catch (IOException | RuntimeException kept) {
            Blast.log("BACKUP: the files of folders that never change of backup", backup.get(InstanceBackupModel.ID),
                "could not be removed -", kept.getMessage());
        }
    }

    private static @NonNull String prefixOf(int volumeId) {
        return ControllerIdentity.token() + "/files/" + InstanceVolumeModel.CODE.prefix() + volumeId;
    }

    private static @NonNull BackupKeys keys() {
        return BackupKeys.of(FieldEncryption.requireKeyring());
    }

    // -- putting back -------------------------------------------------------------------------------------------------

    /** The files of one backup's folders, each list read whole and every file it names established to be there. */
    static final class Held implements AutoCloseable {

        private final List<String> prefixes = new ArrayList<>();

        private final @NonNull Map<BackupManifest.WriteOnceEntry, Map<String, FileSetList.Entry>> files;
        private final @Nullable StorageAdapter storage;

        private Held(@NonNull Map<BackupManifest.WriteOnceEntry, Map<String, FileSetList.Entry>> files,
                     @Nullable StorageAdapter storage) {
            this.files = files;
            this.storage = storage;
        }

        /** From here on older backups' files may be removed again. */
        @Override
        public void close() {
            letGo(this.prefixes);
        }

        @NonNull List<String> names() {
            return this.files.keySet().stream().map(folder -> folder.declaration().name()).toList();
        }

        private @NonNull FileSets setsOf(BackupManifest.@NonNull WriteOnceEntry folder) {
            return new FileSets(Objects.requireNonNull(this.storage), FileSets.prefixOf(folder.listKey()), keys());
        }

        /** Fills the folders of a new app, each made here first; nothing runs on them yet. */
        void fillNew(int instanceId) throws IOException {
            for (var folder : this.files.entrySet()) {
                Row volume = declared(instanceId, folder.getKey().declaration().name());
                Row server = serverOf(volume);
                InstanceVolumes.Located at = InstanceVolumes.locate(volume, server);
                InstanceVolumes.makeOn(server, at.area(), volume, at.hostPath());
                VolumeOperations operations = StorageAreas.operations(server, at.area());
                List<FileSetList.Entry> entries = heldFor(volume, folder.getValue());
                this.feed(folder.getKey(), new ArrayList<>(entries),
                    tar -> operations.restore(at.hostPath(), tar, null, false));
                requireSame(volume, operations, at.hostPath(), entries);
            }
        }

        /**
         * Puts back in the app's present folders what is missing or differs; every other file stays, those written
         * after the backup among them.
         *
         * @return how many files were written
         */
        int putBack(int instanceId) {
            try {
                return this.addMissing(instanceId);
            } catch (IOException unwritten) {
                throw refused(unwritten);
            }
        }

        private int addMissing(int instanceId) throws IOException {
            int written = 0;
            for (var folder : this.files.entrySet()) {
                Row volume = declared(instanceId, folder.getKey().declaration().name());
                Folder stands = new Folder(volume);
                Map<String, FileSource.Found> there = new HashMap<>();
                for (FileSource.Found file : stands.list()) there.put(file.path(), file);
                List<FileSetList.Entry> lacks = new ArrayList<>();
                List<FileSetList.Entry> entries = heldFor(volume, folder.getValue());
                for (FileSetList.Entry entry : entries) {
                    FileSource.Found file = there.get(entry.path());
                    // By size and the whole second, all a restored file's time keeps.
                    if (file == null || !entry.folder() && (file.size() != entry.size()
                            || file.modified().getEpochSecond() != entry.modified().getEpochSecond())) {
                        lacks.add(entry);
                    }
                }
                if (lacks.isEmpty()) continue;
                this.feed(folder.getKey(), lacks, tar -> stands.operations.addFiles(stands.hostPath, tar));
                requireSame(volume, stands.operations, stands.hostPath, entries);
                written += (int) lacks.stream().filter(entry -> !entry.folder()).count();
            }
            return written;
        }

        private void feed(BackupManifest.@NonNull WriteOnceEntry folder, @NonNull List<FileSetList.Entry> entries,
                          @NonNull Unpacks unpacks) throws IOException {
            FileSets sets = this.setsOf(folder);
            // A folder before what lies in it: by path, as the root's own "./" comes first.
            entries.sort(Comparator.comparing(entry -> entry.path().equals("./") ? "" : entry.path()));
            piped(out -> {
                Tar.Writer tar = new Tar.Writer(out);
                sets.openEach(entries, (entry, plain) -> {
                    Access access = Access.of(entry.access());
                    if (entry.folder()) {
                        tar.addDirectory(entry.path().equals("./") ? "./" : "./" + entry.path(), access.mode(),
                            entry.modified().getEpochSecond(), access.owner());
                    } else {
                        tar.addFile("./" + entry.path(), entry.size(), access.mode(),
                            entry.modified().getEpochSecond(), plain, access.owner());
                    }
                });
                tar.finish();
            }, unpacks::from);
        }
    }

    @FunctionalInterface
    private interface Unpacks {

        void from(@NonNull InputStream tar);
    }

    private record Access(Tar.@NonNull Owner owner, int mode) {

        static @NonNull Access of(@Nullable String said) throws IOException {
            String[] parts = said == null ? new String[0] : said.split(":");
            if (parts.length != 3) throw new IOException("A file of the list names no owner and mode");
            return new Access(new Tar.Owner(Long.parseLong(parts[0]), Long.parseLong(parts[1])),
                Integer.parseInt(parts[2], 8));
        }
    }

    /**
     * Reads the lists a manifest names, kept from removal until the answer is closed, and establishes that every file is there, before a restore changes anything.
     *
     * @param folder the one folder asked, null for all
     * @throws Violations naming a file that is not there
     */
    static @NonNull Held require(@NonNull BackupManifest manifest, @Nullable Row backup, @Nullable String folder) {
        try {
            return read(manifest, backup, folder);
        } catch (IOException missing) {
            throw refused(missing);
        }
    }

    /** @return the failure as a refusal in the storage's own words, else in the backup's */
    private static @NonNull Violations refused(@NonNull IOException failed) {
        Violations refused = Violations.ofForm(failed instanceof BackupStorages.Failure told ? told.words()
            : HohenheimMicrocopy.INSTANCE.of("back_up_not_whole"));
        refused.initCause(failed);
        return refused;
    }

    private static @NonNull Held read(@NonNull BackupManifest manifest, @Nullable Row backup, @Nullable String folder)
            throws IOException {
        Map<BackupManifest.WriteOnceEntry, Map<String, FileSetList.Entry>> files = new LinkedHashMap<>();
        if (manifest.writeOnce().isEmpty()) return new Held(files, null);
        StorageAdapter storage = BackupStorages.forTarget(Objects.requireNonNull(backup, "the backup naming the lists")
            .get(InstanceBackupModel.TARGET_ID));
        Held held = new Held(files, storage);
        try {
            establish(held, manifest, storage, folder);
        } catch (IOException | RuntimeException missing) {
            held.close();
            throw missing;
        }
        return held;
    }

    private static void establish(@NonNull Held held, @NonNull BackupManifest manifest, @NonNull StorageAdapter storage,
                                  @Nullable String folder) throws IOException {
        for (BackupManifest.WriteOnceEntry entry : manifest.writeOnce()) {
            if (folder != null && !folder.equals(entry.declaration().name())) continue;
            use(FileSets.prefixOf(entry.listKey()));
            held.prefixes.add(FileSets.prefixOf(entry.listKey()));
            if (!BackupStorages.storedSha256(storage, entry.listKey()).equals(entry.listSha())) {
                throw new BackupStorages.Failure(HohenheimMicrocopy.INSTANCE.of("back_up_not_whole"));
            }
            FileSets sets = held.setsOf(entry);
            Map<String, FileSetList.Entry> listed = sets.read(entry.listKey());
            sets.requireThere(listed.values());
            held.files.put(entry, listed);
        }
    }

    private static @NonNull Row declared(int instanceId, @NonNull String name) {
        for (Row volume : InstanceVolumes.writeOnceFor(instanceId)) {
            if (name.equals(volume.get(InstanceVolumeModel.NAME))) return volume;
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_write_once_not_declared").withArg("name", name));
    }

    /** @return what of a backup's list goes back: nothing below a folder that is left out now, whatever an older one held */
    private static @NonNull List<FileSetList.Entry> heldFor(@NonNull Row volume,
                                                            @NonNull Map<String, FileSetList.Entry> listed) {
        InsideFolders inside = InsideFolders.of(volume);
        return listed.values().stream().filter(entry -> !inside.leavesOut(entry.path())).toList();
    }

    /** @throws Violations naming the first file that does not stand there as the list says */
    private static void requireSame(@NonNull Row volume, @NonNull VolumeOperations operations, @NonNull String hostPath,
                                    @NonNull List<FileSetList.Entry> listed) throws IOException {
        Map<String, Long> sizes = new HashMap<>();
        for (Stands file : listing(operations, hostPath, null, InsideFolders.of(volume))) {
            sizes.put(file.found().path(), file.found().size());
        }
        for (FileSetList.Entry entry : listed) {
            Long size = sizes.get(entry.path());
            if (size == null || !entry.folder() && size != entry.size()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_write_once_not_back")
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME)))
                    .withArg("file", entry.path()));
            }
        }
    }

    static @NonNull Row serverOf(@NonNull Row volume) {
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(
            volume.get(InstanceVolumeModel.INSTANCE_ID)), "the folder's app");
        return Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.canonicalHostId(
            app.get(InstanceModel.HOST_ID))), "the app's server");
    }

    // -- the folder as it stands on its server ------------------------------------------------------------------------

    /** One entry of a folder, with the second its record last changed: what is read again is what changed since. */
    record Stands(FileSource.@NonNull Found found, long changedAt) {
    }

    /** The app's folder on its server: listed there, its new files read as one stream. */
    private static final class Folder implements FileSource {

        private final @NonNull VolumeOperations operations;
        private final @NonNull String hostPath;
        private final @NonNull InsideFolders inside;
        private final @NonNull Map<String, Stands> stands = new HashMap<>();

        Folder(@NonNull Row volume) {
            this(volume, InsideFolders.of(volume));
        }

        Folder(@NonNull Row volume, @NonNull InsideFolders inside) {
            Row server = serverOf(volume);
            InstanceVolumes.Located at = InstanceVolumes.locate(volume, server);
            this.operations = StorageAreas.operations(server, at.area());
            this.hostPath = at.hostPath();
            this.inside = inside;
        }

        @Override
        public @NonNull List<Found> list() throws IOException {
            this.stands.clear();
            List<Found> found = new ArrayList<>();
            for (Stands entry : listing(this.operations, this.hostPath, null, this.inside)) {
                this.stands.put(entry.found().path(), entry);
                found.add(entry.found());
            }
            return found;
        }

        @Override
        public boolean rereads() {
            return false;
        }

        /**
         * AIDEV-NOTE: one tar of what changed since the oldest file wanted, never a list of names: tar walks into no
         * link the app puts in a folder's place meanwhile, which a named path would follow as root.
         */
        @Override
        public void read(@NonNull List<Found> wanted, @NonNull Taker taker) throws IOException {
            Map<String, Found> waits = new HashMap<>();
            long since = Long.MAX_VALUE;
            for (Found file : wanted) {
                waits.put(file.path(), file);
                since = Math.min(since, Objects.requireNonNull(this.stands.get(file.path())).changedAt());
            }
            long from = since;
            piped(out -> this.operations.readFiles(this.hostPath, from, out), in -> {
                Tar.Reader tar = new Tar.Reader(in);
                for (Tar.Entry entry = tar.next(); entry != null; entry = tar.next()) {
                    String path = entry.name().startsWith("./") ? entry.name().substring(2) : entry.name();
                    Found file = entry.kind() == Tar.Kind.FILE ? waits.remove(path) : null;
                    if (file == null) continue;
                    // A storage that must be sent the file anew reads it anew: the stream is past it.
                    boolean[] handed = new boolean[1];
                    taker.take(file, () -> {
                        if (handed[0]) return this.open(path);
                        handed[0] = true;
                        return unclosed(tar.body());
                    });
                }
            });
        }

        @Override
        public @Nullable InputStream open(@NonNull String path) throws IOException {
            Stands now = null;
            for (Stands entry : listing(this.operations, this.hostPath, null, this.inside)) {
                if (entry.found().path().equals(path)) now = entry;
            }
            if (now == null) return null;
            long since = now.changedAt();
            SendingPipe pipe = new SendingPipe(PIPE_BYTES);
            feed(pipe, out -> this.operations.readFiles(this.hostPath, since, out));
            boolean found = false;
            try {
                Tar.Reader tar = new Tar.Reader(pipe.source());
                for (Tar.Entry entry = tar.next(); entry != null; entry = tar.next()) {
                    if (entry.name().equals("./" + path) && entry.kind() == Tar.Kind.FILE) {
                        found = true;
                        return new FilterInputStream(tar.body()) {
                            @Override
                            public void close() {
                                pipe.readerEnded();
                            }
                        };
                    }
                }
            } finally {
                if (!found) pipe.readerEnded();
            }
            // Listed just now and not in what was read: gone only when a second look says so, never by its absence here.
            for (Stands entry : listing(this.operations, this.hostPath, null, this.inside)) {
                if (entry.found().path().equals(path)) {
                    throw new IOException("The file " + path + " stands there and could not be read");
                }
            }
            return null;
        }
    }

    private static @NonNull InputStream unclosed(@NonNull InputStream body) {
        return new FilterInputStream(body) {
            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                return this.in.read(buffer, offset, length);
            }

            @Override
            public void close() {
            }
        };
    }

    /**
     * Gives a folder on its server files of this volume, over those it holds under the same paths.
     *
     * @param paths  the files, by their path in the volume
     * @param to     the storage of the folder that gets them, {@code hostPath} the volume it lies in and {@code below}
     *               its path there
     */
    static void copyInto(@NonNull Row volume, @NonNull Set<String> paths, @NonNull VolumeOperations to,
                         @NonNull String hostPath, @NonNull String below) throws IOException {
        Folder from = new Folder(volume, InsideFolders.NONE);
        List<FileSource.Found> wanted = from.list().stream().filter(file -> paths.contains(file.path())).toList();
        if (wanted.isEmpty()) return;
        piped(out -> {
            Tar.Writer tar = new Tar.Writer(out);
            from.read(wanted, (file, bytes) -> {
                Access access = Access.of(file.access());
                try (InputStream in = bytes.open()) {
                    if (in != null) {
                        tar.addFile("./" + below + "/" + file.path(), file.size(), access.mode(),
                            file.modified().getEpochSecond(), in, access.owner());
                    }
                }
            });
            tar.finish();
        }, in -> to.addFiles(hostPath, in));
    }

    /**
     * @param below  a folder inside the volume, null for the volume itself
     * @param inside what it leaves out: no file or folder below one is listed or judged
     * @return every file and folder there, the folder itself as {@code ./}
     * @throws BackupStorages.Failure naming a link, device or socket: no list holds one, and it is never left out unsaid
     */
    static @NonNull List<Stands> listing(@NonNull VolumeOperations operations, @NonNull String hostPath,
                                         @Nullable String below, @NonNull InsideFolders inside) throws IOException {
        ByteArrayOutputStream listed = new ByteArrayOutputStream();
        operations.listFiles(hostPath, below, listed, LISTING_MOST_BYTES);
        List<Stands> found = new ArrayList<>();
        for (String line : listed.toString(StandardCharsets.UTF_8).split("\0")) {
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", 6);
            if (parts.length != 6) throw new IOException("The folder's listing is unreadable");
            String path = parts[5].equals(".") ? "" : parts[5].substring(2);
            if (inside.leavesOut(path)) continue;
            boolean folder = parts[0].equals("d");
            if (!folder && !parts[0].equals("f")) {
                throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("volume_write_once_no_file")
                    .withArg("file", path));
            }
            String name = !folder ? path : path.isEmpty() ? "./" : path + "/";
            found.add(new Stands(new FileSource.Found(name, folder ? 0 : Long.parseLong(parts[1]), timeOf(parts[2]),
                parts[4]), timeOf(parts[3]).getEpochSecond()));
        }
        if (found.isEmpty()) throw new IOException("The folder could not be listed");
        return found;
    }

    /** @return find's seconds with their fraction ({@code 1735600000.1234567890}) as an instant, to the nanosecond */
    private static @NonNull Instant timeOf(@NonNull String seconds) {
        int dot = seconds.indexOf('.');
        String fraction = dot < 0 ? "" : seconds.substring(dot + 1);
        return Instant.ofEpochSecond(Long.parseLong(dot < 0 ? seconds : seconds.substring(0, dot)),
            Long.parseLong((fraction + "000000000").substring(0, 9)));
    }

    // -- one side writes while the other reads ------------------------------------------------------------------------

    @FunctionalInterface
    private interface Feeds {

        void into(@NonNull OutputStream out) throws IOException;
    }

    @FunctionalInterface
    private interface Drinks {

        void from(@NonNull InputStream in) throws IOException;
    }

    private static final JobRunner FEEDS = JobRunner.createProcessGlobal("write-once-files");

    /** Starts the writing side on a thread of its own, acting as its caller does. */
    private static @NonNull CompletableFuture<Void> feed(@NonNull SendingPipe pipe, @NonNull Feeds feeds) {
        CompletableFuture<Void> fed = new CompletableFuture<>();
        FEEDS.startBlockingThread(ExecutionContext.wrap(() -> {
            try {
                feeds.into(pipe.sink());
                pipe.finish();
                fed.complete(null);
            } catch (Throwable failed) {
                pipe.fail(failed);
                fed.completeExceptionally(failed);
            }
        }));
        return fed;
    }

    /** Has one side write what the other reads; the failure that came first is thrown, the other beside it. */
    private static void piped(@NonNull Feeds feeds, @NonNull Drinks drinks) throws IOException {
        SendingPipe pipe = new SendingPipe(PIPE_BYTES);
        CompletableFuture<Void> fed = feed(pipe, feeds);
        try {
            drinks.from(pipe.source());
            // To its end, whatever the reading side left: only then is it known that the writing side ended well.
            pipe.source().transferTo(OutputStream.nullOutputStream());
        } catch (IOException | RuntimeException broken) {
            pipe.readerEnded();
            Throwable why = failureOf(fed);
            for (Throwable link = broken.getCause(); link != null && why != null; link = link.getCause()) {
                // The reader broke off because the writing did: what stopped that is the reason, in its own words.
                if (link == why) throwAsIs(why);
            }
            if (why != null && why != broken) broken.addSuppressed(why);
            throw broken;
        }
        Throwable why = failureOf(fed);
        if (why != null) throwAsIs(why);
    }

    private static void throwAsIs(@NonNull Throwable why) throws IOException {
        if (why instanceof RuntimeException refused) throw refused;
        if (why instanceof IOException broken) throw broken;
        throw new IOException("The files could not be handed over", why);
    }

    private static @Nullable Throwable failureOf(@NonNull CompletableFuture<Void> fed) {
        try {
            fed.join();
            return null;
        } catch (CompletionException failed) {
            return failed.getCause();
        }
    }
}
