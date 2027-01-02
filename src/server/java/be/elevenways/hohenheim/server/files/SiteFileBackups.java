package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.UploadLedger;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.files.FileSetList;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.backup.files.FileSource;
import be.elevenways.hohenheim.server.backup.files.SeveralFiles;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The backups of a static address's own files ({@link SiteFiles}): each night's and a person's own, and their restore
 * in place or into another address.
 *
 * AIDEV-NOTE: a backup, a restore and the removal of what no backup names are one address's, one at a time
 * ({@link #TURNS}): {@link FileSets} asks that of its caller. A restore in place takes a complete backup of what
 * stands there first, inside the refusal of new writes, and keeps every older backup until it ended: the keep rule run
 * in between could remove the very objects it reads.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SiteFileBackups {

    private static final KeyedLocks<String> TURNS = new KeyedLocks<>();

    private static final UploadLedger LEDGER = new UploadLedger(SiteFileBackupModel.class, SiteFileBackupModel.ID,
        SiteFileBackupModel.TARGET_ID, SiteFileBackupModel.STATUS, SiteFileBackupModel.REMOTE_KEY,
        SiteFileBackupModel.ERROR, SiteFileBackupModel.SHA256, SiteFileBackupModel.CREATED_AT,
        SiteFileBackupModel.UPDATED_AT, "FILE BACKUP");

    private static final Retention.InstanceCaptures RETENTION = new Retention.InstanceCaptures(
        SiteFileBackupModel.class, SiteFileBackupModel.ID, SiteFileBackupModel.SITE_ID, SiteFileBackupModel.STATUS,
        BackupStatus.COMPLETE.key(), HohenheimSettings.Database.BACKUP_RETENTION, "FILE BACKUP");
    private static final AtomicInteger SENDING = new AtomicInteger();

    /** What a run asks before it sends each file: it may wait, or end the run with a {@link BackupStorages.Failure}. */
    @FunctionalInterface
    public interface Way {
        void open() throws IOException;
    }

    /** The refusal of a second backup or restore of an address while one works. */
    public static final String BUSY = "site_backup_busy";

    private SiteFileBackups() {
    }

    /** @return the name of the storage the site chose for the backups of its files, null for this server's default */
    public static @Nullable String chosenStorageOf(@Nullable Map<String, Object> settings) {
        String named = RawValues.trimmed(settings == null ? null
            : settings.get(StaticUpstreamKind.BACKUP_STORAGE.getName()));
        return named.isEmpty() ? null : named;
    }

    /** @return the addresses the nightly backup covers: every live one with own files nobody said needs none */
    public static @NonNull List<Row> covered() {
        return SiteFiles.liveFileSites().stream().filter(site -> !RawValues.isOn(
            RawValues.map(site.get(SiteModel.SETTINGS)), StaticUpstreamKind.BACKUP_NOT_NEEDED)).toList();
    }

    /**
     * @return whether the site is owed a backup: it keeps files, or it had a backup of some, whose removal is itself
     *         something to record; a storage that cannot be read owes one, as what it holds is not known
     */
    public static boolean owes(int siteId) {
        if (newest(siteId, null) != null) return true;
        try {
            return !new Source(siteId).list().isEmpty();
        } catch (IOException | RuntimeException unread) {
            return true;
        }
    }

    /** @return whether a backup of an address's files is being made now by this Hohenheim */
    public static boolean sending() {
        return SENDING.get() > 0;
    }

    /** @return the storage the backups of the site's files go to, its own choice or the default; null for none */
    public static @Nullable Row targetOf(@NonNull Row site) {
        String chosen = chosenStorageOf(RawValues.map(site.get(SiteModel.SETTINGS)));
        String name = chosen != null ? chosen : DatabaseBackups.configuredTargetName();
        return name == null ? null : DatabaseBackups.targetRow(name);
    }

    /** @return why the site's files cannot be backed up now, null when they can */
    public static @Nullable Microcopy refusal(@NonNull Row site) {
        if (!SiteFiles.servesOwnFiles(site)) {
            return HohenheimMicrocopy.VIOLATIONS.of("site_files_off");
        }
        String chosen = chosenStorageOf(RawValues.map(site.get(SiteModel.SETTINGS)));
        Microcopy noDefault = chosen == null ? DatabaseBackups.defaultTargetRefusal() : null;
        if (noDefault != null) {
            return noDefault;
        }
        String name = chosen != null ? chosen : DatabaseBackups.configuredTargetName();
        Row target = name == null ? null : DatabaseBackups.targetRow(name);
        if (target == null) {
            return HohenheimMicrocopy.DATABASE.of("back_up_target_missing").withArg("target", String.valueOf(name));
        }
        return BorgBackups.isBorg(target)
            ? HohenheimMicrocopy.VIOLATIONS.of("site_backup_borg").withArg("storage", name) : null;
    }

    /**
     * Backs the site's files up at once, sending what is new, then keeps the newest as this server's setting says.
     *
     * @return the complete backup's row
     * @throws Violations in words when it could not; the row stays as FAILED
     */
    public static @NonNull Row backUp(int siteId, @NonNull ProgressSink progress) {
        return backUp(siteId, progress, () -> { });
    }

    /** {@link #backUp(int, ProgressSink)}, asking {@code way} before each file it sends. */
    public static @NonNull Row backUp(int siteId, @NonNull ProgressSink progress, @NonNull Way way) {
        try (KeyedLocks.Held turn = turnOf(ownerOf(siteId))) {
            Row made = backUpHeld(SiteFiles.requireSite(siteId), progress, way);
            keep(siteId);
            return made;
        }
    }

    private static KeyedLocks.@NonNull Held turnOf(@NonNull String owner) {
        KeyedLocks.Held turn = TURNS.tryHold(owner);
        if (turn == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(BUSY));
        }
        return turn;
    }

    private static @NonNull Row backUpHeld(@NonNull Row site, @NonNull ProgressSink progress, @NonNull Way way) {
        Microcopy refused = refusal(site);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        int siteId = site.get(SiteModel.ID);
        Row target = Objects.requireNonNull(targetOf(site), "the storage was there a moment ago");
        int targetId = target.get(BackupTargetModel.ID);
        SiteFileBackupModel backups = Models.get(SiteFileBackupModel.class);
        Row backup = backups.createEmptyRow();
        backup.set(SiteFileBackupModel.SITE_ID, siteId);
        backup.set(SiteFileBackupModel.SITE_NAME, String.valueOf((Object) site.get(SiteModel.NAME)));
        backup.set(SiteFileBackupModel.TARGET_ID, targetId);
        backup.set(SiteFileBackupModel.STATUS, BackupStatus.UPLOADING.key());
        backups.save(backup);
        SENDING.incrementAndGet();
        try {
            StorageAdapter storage = BackupStorages.of(target);
            BackupStorages.requireUsable(storage);
            LEDGER.settleOpened(targetId, storage);
            Row before = newest(siteId, targetId);
            Path journal = InstanceBackups.stagingRoot().resolve("file-sets")
                .resolve("site-" + siteId + "-" + targetId + ".journal");
            FileSets.Made made = setsOf(storage, ownerOf(siteId)).send(new Source(siteId),
                before == null ? null : before.get(SiteFileBackupModel.REMOTE_KEY), journal, new FileSets.Watch() {
                    @Override
                    public void beforeSending() throws IOException {
                        way.open();
                    }

                    @Override
                    public void sent(double part) {
                        progress.reportProgress(part);
                    }

                    @Override
                    public void listed(FileSets.@NonNull Made listed) {
                        // On its row before anything can lie under the key: a run cut off here is looked for by it,
                        // and says what it holds once its list is found whole.
                        record(backup, listed);
                        backups.saveWritten(backup);
                    }
                });
            Files.deleteIfExists(journal);
            record(backup, made);
            backup.set(SiteFileBackupModel.STATUS, BackupStatus.COMPLETE.key());
            backups.saveWritten(backup);
            return backup;
        } catch (IOException | RuntimeException failed) {
            Microcopy why = wordsOf(failed);
            backup.set(SiteFileBackupModel.STATUS, BackupStatus.FAILED.key());
            backup.set(SiteFileBackupModel.ERROR, StoredRefusalWords.line(why));
            backups.saveWritten(backup);
            throw refused(why, failed);
        } finally {
            SENDING.decrementAndGet();
        }
    }

    private static void record(@NonNull Row backup, FileSets.@NonNull Made made) {
        backup.set(SiteFileBackupModel.REMOTE_KEY, made.listKey());
        backup.set(SiteFileBackupModel.SHA256, made.listSha());
        backup.set(SiteFileBackupModel.FILES, made.files());
        backup.set(SiteFileBackupModel.SIZE_BYTES, made.bytes());
        backup.set(SiteFileBackupModel.SENT_BYTES, made.sentBytes());
    }

    private static @NonNull Violations refused(@NonNull Microcopy why, @NonNull Exception cause) {
        Violations refused = Violations.ofForm(why);
        refused.initCause(cause);
        return refused;
    }

    /** @return why a backup or restore did not work, in words */
    public static @NonNull Microcopy wordsOf(@NonNull Exception failed) {
        if (failed instanceof BackupStorages.Failure told) return told.words();
        if (failed instanceof Violations refused) return refused.all().getFirst().message();
        Blast.log("FILE BACKUP: failed -", HohenheimViolations.reasonOf(failed));
        return HohenheimMicrocopy.VIOLATIONS.of("site_backup_failed")
            .withArg("reason", HohenheimViolations.reasonOf(failed));
    }

    /** Tells of a nightly backup that failed: nobody waits on one. */
    public static void alert(@NonNull Row site, @NonNull Microcopy why) {
        String name = String.valueOf((Object) site.get(SiteModel.NAME));
        Alerts.trySend(NotificationEvents.BACKUP_FAILED, Alerts.about(SiteModel.MODEL_ID, site.get(SiteModel.ID)),
            HohenheimMicrocopy.ALERT.of("site_backup_failed_subject").withArg("name", name),
            HohenheimMicrocopy.ALERT.of("site_backup_failed_body").withArg("name", name).withArg("reason", why));
    }

    /** @return the newest complete backup of the site's files, on this storage or on any for null */
    public static @Nullable Row newest(int siteId, @Nullable Integer targetId) {
        var query = Models.get(SiteFileBackupModel.class).find().noCache()
            .where(SiteFileBackupModel.SITE_ID.eq(siteId))
            .where(SiteFileBackupModel.STATUS.eq(BackupStatus.COMPLETE.key()));
        if (targetId != null) query = query.where(SiteFileBackupModel.TARGET_ID.eq(targetId));
        // By when it was made: a found one's record is younger than itself.
        return query.orderBy(SiteFileBackupModel.CREATED_AT, SortOrder.DESC)
            .orderBy(SiteFileBackupModel.ID, SortOrder.DESC).first();
    }

    /** @return each listed site's newest complete backup, in one read; a site without one is absent */
    public static @NonNull Map<Integer, Row> newestOf(@NonNull Collection<Integer> siteIds) {
        return newestFirst().where(SiteFileBackupModel.STATUS.eq(BackupStatus.COMPLETE.key()))
            .firstOfEach(SiteFileBackupModel.SITE_ID, siteIds);
    }

    /** @return each listed site's newest backup row whatever its status, in one read; one without any is absent */
    public static @NonNull Map<Integer, Row> latestAttemptOf(@NonNull Collection<Integer> siteIds) {
        return newestFirst().firstOfEach(SiteFileBackupModel.SITE_ID, siteIds);
    }

    private static @NonNull QueryBuilder<Row> newestFirst() {
        // By when it was made: a found one's record is younger than itself.
        return Models.get(SiteFileBackupModel.class).find().noCache()
            .orderBy(SiteFileBackupModel.CREATED_AT, SortOrder.DESC).orderBy(SiteFileBackupModel.ID, SortOrder.DESC);
    }

    /** @return the folder in a storage that holds the files of the address's backups, one address's alone */
    private static @NonNull String ownerOf(int siteId) {
        return ControllerIdentity.token() + "/files/" + SiteModel.CODE.prefix() + siteId;
    }

    /** @return the folder the backup's own list lies in: a found one may be of an address not known here */
    private static @NonNull String ownerOf(@NonNull Row backup) {
        String list = backup.get(SiteFileBackupModel.REMOTE_KEY);
        return list != null ? FileSets.prefixOf(list) : ownerOf(backup.get(SiteFileBackupModel.SITE_ID));
    }

    private static @NonNull FileSets setsOf(@NonNull StorageAdapter storage, @NonNull String owner) {
        return new FileSets(storage, owner, BackupKeys.of(FieldEncryption.requireKeyring()));
    }

    // -- the end of old backups ---------------------------------------------------------------------------------------

    /**
     * Keeps the newest backups of the site as the setting says; what then no list names goes, in its turn. An old one
     * that cannot be removed now stays for the next night: the backup just made is no less whole for it.
     */
    private static void keep(int siteId) {
        Set<Integer> touched = new HashSet<>();
        // A found one is a person's to delete (FoundBackups).
        RETENTION.sweep(siteId, null, SiteFileBackupModel.FOUND_AT.isNull(), old -> {
            touched.add(old.get(SiteFileBackupModel.TARGET_ID));
            try {
                LEDGER.delete(old);
            } catch (RuntimeException stays) {
                Blast.log("FILE BACKUP: an old backup of site", siteId, "stays until its storage answers -",
                    HohenheimViolations.reasonOf(stays));
            }
        });
        Row newest = newest(siteId, null);
        // The storage just written to as well: a run that failed there earlier left objects no list names.
        if (newest != null) touched.add(newest.get(SiteFileBackupModel.TARGET_ID));
        touched.forEach(targetId -> sweep(ownerOf(siteId), targetId));
    }

    private static void sweep(@NonNull String owner, @Nullable Integer targetId) {
        try {
            setsOf(BackupStorages.forTarget(targetId), owner).sweep();
        } catch (RuntimeException closed) {
            Blast.log("FILE BACKUP: what", owner, "keeps no longer is removed when its storage answers -",
                HohenheimViolations.reasonOf(closed));
        }
    }

    /** Removes one backup, and every file no other backup of the site names. */
    public static void delete(@NonNull Row backup) {
        String owner = ownerOf(backup);
        try (KeyedLocks.Held turn = turnOf(owner)) {
            LEDGER.delete(backup);
            sweep(owner, backup.get(SiteFileBackupModel.TARGET_ID));
        }
    }

    /** Settles the backups a stopped Hohenheim left being sent. */
    public static void recoverInterrupted() {
        LEDGER.settleInterrupted();
    }

    /** Looks again at backups whose storage did not answer, and removes what failed ones left. */
    public static void settleSent() {
        LEDGER.lookAgain(new UploadLedger.Looked() {
            @Override
            public void whole(@NonNull Row row) {
            }

            @Override
            public void lost(@NonNull Row row, @NonNull Microcopy why) {
                Row site = Models.get(SiteModel.class).findById(row.get(SiteFileBackupModel.SITE_ID));
                if (site != null) alert(site, why);
            }
        });
        LEDGER.sweepLeftovers();
    }

    // -- restore ------------------------------------------------------------------------------------------------------

    /**
     * What a restore did.
     *
     * @param before  the backup taken of what stood there first, null for a restore into another address
     * @param written how many files it wrote; those that stood there as they were in the backup were left alone
     * @param removed how many files of later than the backup it removed
     */
    public record Restored(@Nullable Row before, int written, int removed) {
    }

    /**
     * Puts the files of a backup back where they came from: all of them, the folder then as it was, or one file or
     * folder, nothing else touched.
     *
     * @param path the one file or folder, null or blank for all
     */
    public static @NonNull Restored restoreInPlace(@NonNull Row backup, @Nullable String path,
                                                   @NonNull ProgressSink progress) {
        int siteId = backup.get(SiteFileBackupModel.SITE_ID);
        return restore(backup, siteId, path, true, progress);
    }

    /** Puts the files of a backup into another address's own files; what stands there under other paths stays. */
    public static @NonNull Restored restoreInto(@NonNull Row backup, int siteId, @Nullable String path,
                                                @NonNull ProgressSink progress) {
        if (Objects.equals(siteId, backup.get(SiteFileBackupModel.SITE_ID))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_backup_same_address"));
        }
        return restore(backup, siteId, path, false, progress);
    }

    private static @NonNull Restored restore(@NonNull Row backup, int siteId, @Nullable String path, boolean inPlace,
                                             @NonNull ProgressSink progress) {
        String owner = ownerOf(backup);
        Row site = SiteFiles.requireSite(siteId);
        String wanted = pathOf(path);
        // The turn of the backup's owner: none of its objects may go while they are read.
        try (KeyedLocks.Held turn = turnOf(owner);
             SiteFiles.Moving still = SiteFiles.moveStarts(siteId, HohenheimMicrocopy.VIOLATIONS.of(
                 "site_files_restoring"))) {
            FileSets sets = setsOf(BackupStorages.forTarget(backup.get(SiteFileBackupModel.TARGET_ID)), owner);
            List<FileSetList.Entry> entries = new ArrayList<>();
            for (FileSetList.Entry entry : sets.read(backup.get(SiteFileBackupModel.REMOTE_KEY)).values()) {
                if (wanted.isEmpty() || entry.path().equals(wanted) || entry.path().startsWith(wanted + "/")) {
                    entries.add(entry);
                }
            }
            if (entries.isEmpty() && !wanted.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_backup_no_such_file")
                    .withArg("path", "/" + wanted));
            }
            // Every file it needs lies in the storage with its size before anything is changed; one damaged there is
            // found as it is read, and then the backup taken first is what stood here.
            sets.requireThere(entries);
            boolean whole = inPlace && wanted.isEmpty();
            requireRoom(site, entries, whole);
            Row before = inPlace ? backUpHeld(site, ProgressSink.SILENT, () -> { }) : null;
            int written;
            int removed;
            try {
                written = write(siteId, sets, entries, progress);
                removed = whole ? removeOthers(siteId, entries) : 0;
            } catch (IOException | RuntimeException broken) {
                if (before == null) throw broken;
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("site_backup_restore_unfinished")
                    .withArg("reason", wordsOf(broken)).withArg("before", String.valueOf((Object) Objects
                        .requireNonNullElse(RecordCodes.nameUnjudged(SiteFileBackupModel.MODEL_ID, String.valueOf(
                            (Object) before.get(SiteFileBackupModel.ID))), ""))), broken);
            }
            if (inPlace) keep(siteId);
            return new Restored(before, written, removed);
        } catch (IOException | StorageException failed) {
            throw refused(wordsOf(failed), failed);
        } finally {
            SiteFiles.forget(siteId);
        }
    }

    /** @return the path as a list names one: no slash before or after it */
    private static @NonNull String pathOf(@Nullable String path) {
        String text = path == null ? "" : path.strip();
        while (text.startsWith("/")) text = text.substring(1);
        while (text.endsWith("/")) text = text.substring(0, text.length() - 1);
        return text;
    }

    /** @throws Violations {@code site_files_full} when the files would then hold more than the address may */
    private static void requireRoom(@NonNull Row site, @NonNull List<FileSetList.Entry> entries, boolean whole)
            throws IOException {
        Set<String> paths = new HashSet<>();
        long incoming = 0;
        for (FileSetList.Entry entry : entries) {
            paths.add(entry.path());
            incoming += entry.size();
        }
        long after = incoming;
        if (!whole) {
            for (FileSource.Found file : new Source(site.get(SiteModel.ID)).list()) {
                if (!paths.contains(file.path())) after += file.size();
            }
        }
        long limit = SiteFiles.limitBytesOf(RawValues.map(site.get(SiteModel.SETTINGS)));
        if (after > limit) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_full").withArg("bytes", limit)
                .withArg("after", after).withArg("incoming", incoming));
        }
    }

    private static int write(int siteId, @NonNull FileSets sets, @NonNull List<FileSetList.Entry> entries,
                             @NonNull ProgressSink progress) throws IOException {
        StoredFileTree tree = SiteFiles.treeOf(siteId);
        StorageAdapter storage = tree.storage();
        int[] written = new int[1];
        int[] walked = new int[1];
        try (SeveralFiles<Boolean> several = SeveralFiles.asTheyCome()) {
            for (FileSetList.Entry entry : entries) {
                several.hand(entry.size(), () -> putBack(storage, SiteFiles.keysOf(siteId) + entry.path(), sets, entry),
                    wrote -> {
                        if (wrote) written[0]++;
                        progress.reportProgress((double) ++walked[0] / entries.size());
                    });
            }
            several.finish();
        }
        return written[0];
    }

    /** @return whether the file was written, false for one that stands there as the backup has it */
    private static boolean putBack(@NonNull StorageAdapter storage, @NonNull String key, @NonNull FileSets sets,
                                   FileSetList.@NonNull Entry entry) throws IOException {
        StoredObject stands = storage.stat(key);
        if (stands != null && stands.size() == entry.size() && storage.storedSha256(key).equals(entry.sha256())) {
            return false;
        }
        try (InputStream in = sets.open(entry)) {
            storage.put(key, in, PutOptions.builder().contentLength(entry.size()).durable().build());
        }
        if (!storage.storedSha256(key).equals(entry.sha256())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_copy_unverified")
                .withArg("file", entry.path()));
        }
        return true;
    }

    private static int removeOthers(int siteId, @NonNull List<FileSetList.Entry> entries) {
        StorageAdapter storage = SiteFiles.treeOf(siteId).storage();
        Set<String> kept = new HashSet<>();
        for (FileSetList.Entry entry : entries) kept.add(SiteFiles.keysOf(siteId) + entry.path());
        List<String> others = storage.list(SiteFiles.keysOf(siteId)).stream().filter(key -> !kept.contains(key)).toList();
        storage.deleteAll(others);
        return others.size();
    }

    /** The site's own files as a backup reads them, from every storage the site reads. */
    private record Source(int siteId) implements FileSource {

        @Override
        public @NonNull List<Found> list() throws IOException {
            String keys = SiteFiles.keysOf(this.siteId);
            try {
                return SiteFiles.treeOf(this.siteId).storage().objects(keys).stream()
                    .map(object -> new Found(object.key().substring(keys.length()), object.size(),
                        object.lastModified())).toList();
            } catch (StorageException failed) {
                throw new IOException(failed.getMessage(), failed);
            }
        }

        @Override
        public @Nullable InputStream open(@NonNull String path) throws IOException {
            StorageAdapter storage = SiteFiles.treeOf(this.siteId).storage();
            String key = SiteFiles.keysOf(this.siteId) + path;
            try {
                return storage.stat(key) == null ? null : storage.get(key);
            } catch (StorageException failed) {
                if (failed.kind() == StorageException.Kind.NOT_FOUND) return null;
                throw new IOException(failed.getMessage(), failed);
            }
        }
    }
}
