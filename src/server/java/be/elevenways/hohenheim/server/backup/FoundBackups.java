package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.files.FileSetList;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.database.DumpHead;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

/**
 * Looks through a storage for the backups and dumps it holds that Hohenheim has no record of, and gives each that it
 * could open whole a record a restore can use. A Hohenheim put back from its recovery archive knows no backup made
 * after that archive; this is how it learns of them.
 *
 * AIDEV-NOTE: nothing is taken on a name. An artifact gets its record only after it was read from its first byte to its
 * last with a key this Hohenheim holds; one that could not be is named with why ({@link Unopened}), left where it is
 * and never given a record. Whose it is, is said only when it is certain: this installation made it, and the app,
 * database or address of that number stands here since before it was made; otherwise its record names none, and a
 * restore as a new one is what it is for.
 *
 * AIDEV-NOTE: a found backup is never counted nor removed by a keep rule ({@code found_at}): a look can find one older
 * than those a rule keeps, which would push a newer one out. It is a person's to delete, as in a Borg repository.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class FoundBackups {

    /** How many of the files that could not be opened a storage remembers by name. */
    private static final int NAMED = 50;

    private static final KeyedLocks<Integer> LOOKING = new KeyedLocks<>();

    private FoundBackups() {
    }

    /** A file of a backup's name that gave no record: where it lies and why. */
    public record Unopened(@NonNull String key, @NonNull Microcopy why) {
    }

    /**
     * What a look found.
     *
     * @param at       when it ended
     * @param backups  how many backups of apps and of addresses' files got a record
     * @param dumps    how many dumps of databases did
     * @param unopened the first {@link #NAMED} files that could not be opened
     * @param more     how many others could not be
     */
    public record Looked(@NonNull Instant at, int backups, int dumps, @NonNull List<Unopened> unopened, int more) {

        /** @return the look as its storage keeps it */
        @NonNull Map<String, Object> stored() {
            List<Map<String, Object>> files = new ArrayList<>();
            for (Unopened file : this.unopened) {
                files.add(Map.of("key", file.key(), "why", String.valueOf(StoredRefusalWords.line(file.why()))));
            }
            return new LinkedHashMap<>(Map.of("at", this.at.toString(), "backups", this.backups, "dumps", this.dumps,
                "unopened", files, "more", this.more));
        }

        /** @return the storage's newest look, null when none was made */
        public static @Nullable Looked of(@NonNull Row storage) {
            Map<String, Object> stored = RawValues.map(storage.get(BackupTargetModel.LOOKED));
            if (!(stored.get("at") instanceof String at)) {
                return null;
            }
            List<Unopened> files = new ArrayList<>();
            for (Object file : RawValues.list(stored.get("unopened"))) {
                Map<String, Object> said = RawValues.map(file);
                Microcopy why = StoredRefusalWords.read(String.valueOf(said.get("why")));
                files.add(new Unopened(String.valueOf(said.get("key")), why != null ? why : words("found_not_whole")));
            }
            return new Looked(Instant.parse(at), number(stored.get("backups")), number(stored.get("dumps")), files,
                number(stored.get("more")));
        }

        private static int number(@Nullable Object value) {
            return value instanceof Number count ? count.intValue() : 0;
        }
    }

    /**
     * One file of a backup's name without a record.
     *
     * @param waits the record that waits to learn what lies there ({@link #waits}), null for none
     */
    private record Lying(@NonNull StoredName name, @Nullable Row waits) {

        @NonNull String key() {
            return this.name.key();
        }

        @NonNull Instant made() {
            return this.name.made();
        }

        @NonNull String owner() {
            return this.name.owner();
        }
    }

    /**
     * Looks through one storage, one look of it at a time, and keeps on it what was found.
     *
     * @param progress told the part of what lies there that was looked at
     * @param stop     asked before each file; a look that stops keeps what it gave a record and remembers nothing else
     * @return what it found, null when it was stopped
     * @throws IOException when the storage cannot be read, whatever was given a record before that
     */
    public static @Nullable Looked look(@NonNull Row storage, @NonNull DoubleConsumer progress,
                                        @NonNull BooleanSupplier stop) throws IOException {
        int storageId = storage.get(BackupTargetModel.ID);
        try (KeyedLocks.Held turn = LOOKING.hold(storageId)) {
            Looked looked = BorgBackups.isBorg(storage) ? inRepository(storage, stop)
                : inFiles(BackupStorages.of(storage), storageId, progress, stop);
            if (looked != null) {
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storageId))
                    .assign(BackupTargetModel.LOOKED, looked.stored()).updateAll();
                Blast.log("BACKUP: looked through storage", String.valueOf((Object) storage.get(BackupTargetModel.NAME)),
                    "-", looked.backups(), "backups and", looked.dumps(), "dumps without a record were added,",
                    looked.unopened().size() + looked.more(), "files could not be opened");
            }
            return looked;
        }
    }

    /**
     * A Borg repository's own whole read takes in a few archives without a record at a time (BorgBackups.read); it is
     * read until it finds no more. What opens it opens every archive in it.
     */
    private static @Nullable Looked inRepository(@NonNull Row storage, @NonNull BooleanSupplier stop)
            throws IOException {
        int id = storage.get(BackupTargetModel.ID);
        long backups = count(InstanceBackupModel.class, InstanceBackupModel.TARGET_ID, id);
        long dumps = count(DatabaseDumpModel.class, DatabaseDumpModel.TARGET_ID, id);
        long before;
        long after = backups + dumps;
        do {
            if (stop.getAsBoolean()) {
                return null;
            }
            before = after;
            BorgBackups.read(storage);
            after = count(InstanceBackupModel.class, InstanceBackupModel.TARGET_ID, id)
                + count(DatabaseDumpModel.class, DatabaseDumpModel.TARGET_ID, id);
        } while (after > before);
        long allBackups = count(InstanceBackupModel.class, InstanceBackupModel.TARGET_ID, id);
        return new Looked(Now.instant(), (int) (allBackups - backups), (int) (after - allBackups - dumps), List.of(), 0);
    }

    private static long count(@NonNull Class<? extends Model> ledger, @NonNull IntegerField target, int storageId) {
        return Models.get(ledger).find().noCache().where(target.eq(storageId)).count();
    }

    private static @Nullable Looked inFiles(@NonNull StorageAdapter storage, int storageId,
                                            @NonNull DoubleConsumer progress, @NonNull BooleanSupplier stop)
            throws IOException {
        // The storage first, the records after: a backup that lands between the two has its record by then.
        List<String> keys = BackupStorages.list(storage, "");
        List<Lying> unrecorded = unrecorded(keys, storageId);
        int backups = 0;
        int dumps = 0;
        int done = 0;
        List<Unopened> unopened = new ArrayList<>();
        for (Lying lying : unrecorded) {
            if (stop.getAsBoolean()) {
                return null;
            }
            progress.accept((double) done++ / unrecorded.size());
            try {
                switch (lying.name().what()) {
                    case APP -> takeApp(storage, storageId, lying);
                    case DUMP -> takeDump(storage, storageId, lying);
                    case SITE -> takeSite(storage, storageId, lying);
                }
                if (lying.name().what() == StoredName.What.DUMP) {
                    dumps++;
                } else {
                    backups++;
                }
            } catch (IOException | RuntimeException refused) {
                StorageException unread = AsyncFailures.first(refused, StorageException.class);
                if (unread != null && unread.kind() != StorageException.Kind.NOT_FOUND) {
                    // The storage failed, not the file: nothing is said of what was not read.
                    throw BackupStorages.storageFailed("read " + lying.key(), refused);
                }
                if (BackupStorages.Failure.unanswered(refused)) {
                    throw refused;
                }
                if (!BackupStorages.exists(storage, lying.key())) {
                    // Removed since it was listed, by a keep rule or a person.
                    continue;
                }
                Blast.log("BACKUP: the file", lying.key(), "has no record and could not be opened -",
                    refused.getMessage());
                Microcopy why = whyNot(refused);
                unopened.add(new Unopened(lying.key(), why));
                if (lying.waits() != null) {
                    lost(lying.waits(), why);
                }
            }
        }
        return new Looked(Now.instant(), backups, dumps, List.copyOf(unopened.subList(0, Math.min(NAMED,
            unopened.size()))), Math.max(0, unopened.size() - NAMED));
    }

    /** Ends a record that waited as failed: its key goes, so nothing ever removes a file nobody could open. */
    private static void lost(@NonNull Row row, @NonNull Microcopy why) {
        Model ledger = row.getModel();
        if (ledger instanceof InstanceBackupModel) {
            row.set(InstanceBackupModel.STATUS, BackupStatus.FAILED.key());
            row.set(InstanceBackupModel.ERROR, StoredRefusalWords.line(why));
            row.set(InstanceBackupModel.REMOTE_KEY, null);
        } else if (ledger instanceof DatabaseDumpModel) {
            row.set(DatabaseDumpModel.STATUS, BackupStatus.FAILED.key());
            row.set(DatabaseDumpModel.ERROR, StoredRefusalWords.line(why));
            row.set(DatabaseDumpModel.REMOTE_KEY, null);
        } else {
            row.set(SiteFileBackupModel.STATUS, BackupStatus.FAILED.key());
            row.set(SiteFileBackupModel.ERROR, StoredRefusalWords.line(why));
            row.set(SiteFileBackupModel.REMOTE_KEY, null);
        }
        ledger.saveWritten(row);
    }

    private static @NonNull Microcopy whyNot(@NonNull Exception refused) {
        for (Throwable cause = refused; cause != null; cause = cause.getCause()) {
            if (cause instanceof BackupCipher.NoKey) {
                return words("found_no_key");
            }
            if (cause instanceof BackupStorages.Failure told) {
                return told.words();
            }
        }
        return words("found_not_whole");
    }

    /**
     * @return what lies there that no record names, the newest of every owner first, so that what is missed most is
     *         known soonest
     */
    private static @NonNull List<Lying> unrecorded(@NonNull List<String> keys, int storageId) {
        Map<String, Row> recorded = new HashMap<>();
        recorded(recorded, InstanceBackupModel.class, InstanceBackupModel.TARGET_ID, InstanceBackupModel.REMOTE_KEY,
            storageId);
        recorded(recorded, DatabaseDumpModel.class, DatabaseDumpModel.TARGET_ID, DatabaseDumpModel.REMOTE_KEY,
            storageId);
        recorded(recorded, SiteFileBackupModel.class, SiteFileBackupModel.TARGET_ID, SiteFileBackupModel.REMOTE_KEY,
            storageId);
        List<Lying> lying = new ArrayList<>();
        for (String key : keys) {
            Row row = recorded.get(key);
            if (row != null && !waits(row)) {
                continue;
            }
            StoredName name = StoredName.of(key);
            if (name != null) {
                lying.add(new Lying(name, row));
            }
        }
        lying.sort(Comparator.comparing(Lying::made).reversed());
        Map<String, Integer> nth = new HashMap<>();
        Map<Lying, Integer> ranks = new HashMap<>();
        for (Lying found : lying) {
            ranks.put(found, nth.merge(found.name().installation() + "/" + found.name().what() + "/" + found.owner(), 1,
                Integer::sum));
        }
        lying.sort(Comparator.comparing(ranks::get));
        return lying;
    }

    private static void recorded(@NonNull Map<String, Row> into, @NonNull Class<? extends Model> ledger,
                                 @NonNull IntegerField target, @NonNull StringField key, int storageId) {
        for (Row row : Models.get(ledger).find().noCache().where(target.eq(storageId)).all()) {
            if (row.get(key) != null) {
                into.put(row.get(key), row);
            }
        }
    }

    /**
     * @return whether a record of the key waits for this look: an archive that was being sent when the recovery
     *         archive this Hohenheim was put back from was made (UploadLedger), whose checksum nobody wrote down
     */
    private static boolean waits(@NonNull Row row) {
        EnumField status = row.getModel() instanceof InstanceBackupModel ? InstanceBackupModel.STATUS
            : row.getModel() instanceof DatabaseDumpModel ? DatabaseDumpModel.STATUS : SiteFileBackupModel.STATUS;
        StringField sha256 = row.getModel() instanceof InstanceBackupModel ? InstanceBackupModel.SHA256
            : row.getModel() instanceof DatabaseDumpModel ? DatabaseDumpModel.SHA256 : SiteFileBackupModel.SHA256;
        return BackupStatus.UNCHECKED.key().equals(row.get(status)) && row.get(sha256) == null;
    }

    // -- an app's backup ----------------------------------------------------------------------------------------------

    private static void takeApp(@NonNull StorageAdapter storage, int storageId, @NonNull Lying lying)
            throws IOException {
        BackupArchive.Whole whole = BackupArchive.readWhole(BackupStorages.open(storage, lying.key()), lying.key(),
            keys());
        BackupManifest manifest = whole.manifest();
        Map<String, Object> summary = new LinkedHashMap<>(manifest.toSummary());
        List<Map<String, Object>> folders = new ArrayList<>();
        for (BackupManifest.WriteOnceEntry folder : manifest.writeOnce()) {
            // Its files lie beside the archive: a list that cannot be read, or a file gone, is a backup not whole.
            FileSets sets = new FileSets(storage, FileSets.prefixOf(folder.listKey()), keys());
            sets.requireThere(sets.read(folder.listKey()).values());
            folders.add(new LinkedHashMap<>(Map.of("name", folder.declaration().name(), "key", folder.listKey(),
                "files", folder.files(), "bytes", folder.bytes())));
        }
        if (!folders.isEmpty()) {
            summary.put(InstanceBackupModel.SUMMARY_WRITE_ONCE, folders);
        }
        summary.put(InstanceBackupModel.SUMMARY_FOUND, true);
        Model backups = Models.get(InstanceBackupModel.class);
        Row row = lying.waits() != null ? lying.waits() : backups.createEmptyRow();
        if (lying.waits() == null && lying.name().own()) {
            Row app = Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.ID.eq(Integer.valueOf(lying.owner()))).first();
            if (app != null && stoodBefore(app.get(InstanceModel.CREATED_AT), lying)
                    && manifest.kind().equals(app.get(InstanceModel.KIND))) {
                row.set(InstanceBackupModel.INSTANCE_ID, app.get(InstanceModel.ID));
            }
        }
        row.set(InstanceBackupModel.TARGET_ID, storageId);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        row.set(InstanceBackupModel.ERROR, null);
        row.set(InstanceBackupModel.REMOTE_KEY, lying.key());
        row.set(InstanceBackupModel.SHA256, whole.sha256());
        row.set(InstanceBackupModel.SIZE_BYTES, whole.size());
        row.set(InstanceBackupModel.SUMMARY, summary);
        row.set(InstanceBackupModel.STARTED_AT, lying.made());
        row.set(InstanceBackupModel.FINISHED_AT, lying.made());
        row.set(InstanceBackupModel.CREATED_AT, lying.made());
        row.set(InstanceBackupModel.FOUND_AT, Now.instant());
        backups.save(row);
    }

    // -- a database's dump --------------------------------------------------------------------------------------------

    private static void takeDump(@NonNull StorageAdapter storage, int storageId, @NonNull Lying lying)
            throws IOException {
        DumpHead head = new DumpHead();
        DumpSource.Sealed.Read read = DumpSource.Sealed.read(BackupStorages.open(storage, lying.key()), lying.key(),
            keys(), null, head);
        Model dumps = Models.get(DatabaseDumpModel.class);
        Row row = lying.waits() != null ? lying.waits() : dumps.createEmptyRow();
        if (lying.waits() == null) {
            Row named = lying.name().own() ? Models.get(DatabaseModel.class).findByName(lying.owner()) : null;
            Row known = named != null && stoodBefore(named.get(DatabaseModel.CREATED_AT), lying) ? named : null;
            ManagedDatabase.Engine written = head.engine();
            ManagedDatabase.Engine engine = written != null || known == null ? written
                : ManagedDatabase.Engine.forToken(known.get(DatabaseModel.ENGINE));
            if (engine == null) {
                throw new BackupStorages.Failure(words("found_engine_unknown"));
            }
            Row database = known != null && engine.token().equals(known.get(DatabaseModel.ENGINE)) ? known : null;
            row.set(DatabaseDumpModel.ENGINE, engine.token());
            row.set(DatabaseDumpModel.DATABASE_NAME, lying.owner());
            if (database != null) {
                row.set(DatabaseDumpModel.DATABASE_ID, database.get(DatabaseModel.ID));
                row.set(DatabaseDumpModel.DB_NAME, database.get(DatabaseModel.DB_NAME));
            }
            row.set(DatabaseDumpModel.IMAGE, imageFor(database, engine));
        }
        StoredObject object = storedAt(storage, lying.key());
        row.set(DatabaseDumpModel.TARGET_ID, storageId);
        row.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
        row.set(DatabaseDumpModel.ERROR, null);
        row.set(DatabaseDumpModel.REMOTE_KEY, lying.key());
        row.set(DatabaseDumpModel.SHA256, read.sha256());
        row.set(DatabaseDumpModel.SIZE_BYTES, object.size());
        row.set(DatabaseDumpModel.SUMMARY, new LinkedHashMap<>(Map.of(InstanceBackupModel.SUMMARY_FOUND, true)));
        row.set(DatabaseDumpModel.CREATED_AT, lying.made());
        row.set(DatabaseDumpModel.FOUND_AT, Now.instant());
        dumps.save(row);
    }

    /**
     * The image a restore of the dump into a new database runs: that of the database's newest dump, else of the
     * database itself, else what a new database of that engine gets, which reads the dumps of older versions too.
     */
    private static @NonNull String imageFor(@Nullable Row database, ManagedDatabase.@NonNull Engine engine) {
        if (database == null) {
            return engine.createdImage(null);
        }
        Row before = Models.get(DatabaseDumpModel.class).find()
            .where(DatabaseDumpModel.DATABASE_ID.eq(database.get(DatabaseModel.ID)))
            .where(DatabaseDumpModel.IMAGE.isNotNull()).orderBy(DatabaseDumpModel.CREATED_AT, SortOrder.DESC)
            .orderBy(DatabaseDumpModel.ID, SortOrder.DESC).first();
        return engine.createdImage(before != null ? before.get(DatabaseDumpModel.IMAGE)
            : database.get(DatabaseModel.IMAGE));
    }

    // -- the files of a static address --------------------------------------------------------------------------------

    private static void takeSite(@NonNull StorageAdapter storage, int storageId, @NonNull Lying lying)
            throws IOException {
        FileSets sets = new FileSets(storage, FileSets.prefixOf(lying.key()), keys());
        Map<String, FileSetList.Entry> files = sets.read(lying.key());
        sets.requireThere(files.values());
        Model backups = Models.get(SiteFileBackupModel.class);
        Row row = lying.waits() != null ? lying.waits() : backups.createEmptyRow();
        if (lying.waits() == null && lying.name().own()) {
            Row site = Models.get(SiteModel.class).find().withTrashed()
                .where(SiteModel.ID.eq(Integer.valueOf(lying.owner()))).first();
            if (site != null && stoodBefore(site.get(SiteModel.CREATED_AT), lying)) {
                row.set(SiteFileBackupModel.SITE_ID, site.get(SiteModel.ID));
                row.set(SiteFileBackupModel.SITE_NAME, site.get(SiteModel.NAME));
            }
        }
        if (row.get(SiteFileBackupModel.SITE_NAME) == null) {
            row.set(SiteFileBackupModel.SITE_NAME, SiteModel.CODE.prefix() + lying.owner());
        }
        row.set(SiteFileBackupModel.TARGET_ID, storageId);
        row.set(SiteFileBackupModel.STATUS, BackupStatus.COMPLETE.key());
        row.set(SiteFileBackupModel.ERROR, null);
        row.set(SiteFileBackupModel.REMOTE_KEY, lying.key());
        row.set(SiteFileBackupModel.SHA256, BackupStorages.storedSha256(storage, lying.key()));
        row.set(SiteFileBackupModel.FILES, (int) files.values().stream().filter(file -> !file.folder()).count());
        row.set(SiteFileBackupModel.SIZE_BYTES, files.values().stream().mapToLong(FileSetList.Entry::size).sum());
        row.set(SiteFileBackupModel.CREATED_AT, lying.made());
        row.set(SiteFileBackupModel.FOUND_AT, Now.instant());
        backups.save(row);
    }

    // -- what they share ----------------------------------------------------------------------------------------------

    /**
     * @return whether a record of that age can be the one a backup was made of: an installation put back from an older
     *         archive gives a number again that a later record had
     */
    private static boolean stoodBefore(@Nullable Instant created, @NonNull Lying lying) {
        // A backup's key names the second it began in.
        return created == null || !created.isAfter(lying.made().plusSeconds(1));
    }

    private static @NonNull StoredObject storedAt(@NonNull StorageAdapter storage, @NonNull String key)
            throws IOException {
        StoredObject object;
        try {
            object = storage.stat(key);
        } catch (StorageException failed) {
            throw new IOException(failed.getMessage(), failed);
        }
        if (object == null) {
            throw new IOException("Nothing lies under " + key + " any more");
        }
        return object;
    }

    private static @NonNull BackupKeys keys() {
        return BackupKeys.of(FieldEncryption.requireKeyring());
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
