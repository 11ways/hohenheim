package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.UploadLedger;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.DurableFiles;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The stored dumps of managed databases: every dump (the nightly task, "Back up now", an in-place restore's
 * pre-restore backup) is compressed and encrypted with the field-encryption keyring in one pass and stored on THE
 * backup target the {@code database.backup_target} setting names, and recorded as a {@link DatabaseDumpModel} row a
 * restore lists.
 *
 * AIDEV-NOTE: the target is the ONE path a dump takes. The local directory that used to be the record is now only
 * the staging area: owner-only, each dump's or restore's directory deleted in a finally block, and swept at boot
 * ({@link #recoverInterrupted}) of whatever a killed controller left there; a filesystem target is how a dump stays
 * on this machine. A row goes
 * COMPLETE only after the target re-hashed the committed artifact and the hash matched the uploaded bytes, the
 * InstanceBackups rule, and a restore re-hashes what it downloads against that row before it decrypts.
 *
 * AIDEV-NOTE: dumps written by the directory store before this ledger existed ({@code <backup_path>/<name>/*.sql})
 * are left where they are, unencrypted and unlisted: nothing here reads, prunes or deletes them. They stay restorable
 * through the Restore tab's upload, and the operator removes them by hand once the target holds enough dumps.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class DatabaseBackups {

    /** The magic of a dump written uncompressed, before dumps were compressed; still read, never written. */
    static final byte[] MAGIC_PLAIN = {'H', 'D', 'B', '1'};

    /** The magic of a dump zlib-compressed before its encryption ({@link BackupCipher#encryptDeflated}). */
    static final byte[] MAGIC_DEFLATED = {'H', 'D', 'B', '2'};

    /** The suffix of an encrypted dump's key, after the engine's own extension. */
    static final String ENCRYPTED_SUFFIX = ".hdb";

    /** Subdirectory of the backup path dumps are staged in before upload, never kept. */
    public static final String STAGING_SUBDIRECTORY = "database-staging";

    private static final Retention.InstanceCaptures RETENTION = new Retention.InstanceCaptures(
        DatabaseDumpModel.class, DatabaseDumpModel.ID, DatabaseDumpModel.DATABASE_ID, DatabaseDumpModel.STATUS,
        BackupStatus.COMPLETE.key(), HohenheimSettings.Database.BACKUP_RETENTION, "DUMP");

    private static final UploadLedger LEDGER = new UploadLedger(DatabaseDumpModel.class, DatabaseDumpModel.ID,
        DatabaseDumpModel.TARGET_ID,
        DatabaseDumpModel.STATUS, DatabaseDumpModel.REMOTE_KEY, DatabaseDumpModel.ERROR,
        DatabaseDumpModel.CREATED_AT, DatabaseDumpModel.UPDATED_AT, "DUMP");

    /**
     * One complete dump on the target.
     *
     * @param id    its ledger row
     * @param at    when it was taken
     * @param bytes the encrypted artifact's size
     */
    public record Stored(int id, @NonNull Instant at, long bytes) {

        static @NonNull Stored of(@NonNull Row dump) {
            Long size = dump.get(DatabaseDumpModel.SIZE_BYTES);
            Instant at = dump.get(DatabaseDumpModel.CREATED_AT);
            return new Stored(dump.get(DatabaseDumpModel.ID), at != null ? at : Instant.EPOCH,
                size != null ? size : 0L);
        }
    }

    /** The resolved destination of the dumps: its record and its storage. */
    private record Destination(int targetId, @NonNull String name, @NonNull StorageAdapter target) {}

    private DatabaseBackups() {
    }

    /** @return the backup target name the setting holds, null when none is set: every database's and app's default */
    public static @Nullable String configuredTargetName() {
        String name = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_TARGET);
        return name == null || name.isBlank() ? null : name.trim();
    }

    /**
     * @return the name of the storage the database's dumps go to: its own when it chose one, else the server's
     *         default; null when neither names one (its own gone included)
     */
    public static @Nullable String targetNameFor(@NonNull Row database) {
        Integer own = database.get(DatabaseModel.BACKUP_TARGET_ID);
        if (own == null) {
            return configuredTargetName();
        }
        Row row = targetRowFor(own);
        return row == null ? null : String.valueOf((Object) row.get(BackupTargetModel.NAME));
    }

    /**
     * The one resolution of where a record's backups go, for databases and apps alike.
     *
     * @param own the storage the record chose, null when it chose none
     * @return that storage, else the server's default storage; null when the chosen one is gone, or none is chosen
     *         and no default exists
     */
    public static @Nullable Row targetRowFor(@Nullable Integer own) {
        if (own != null) {
            return Models.get(BackupTargetModel.class).findById(own);
        }
        String name = configuredTargetName();
        return name == null ? null : targetRow(name);
    }

    /** @return why no dump of the database can be stored now (no storage chosen or set, or it is gone), else null */
    public static @Nullable Microcopy targetRefusal(@NonNull Row database) {
        if (database.get(DatabaseModel.BACKUP_TARGET_ID) != null) {
            return targetNameFor(database) == null ? HohenheimMicrocopy.DATABASE.of("back_up_own_target_missing")
                : null;
        }
        return defaultTargetRefusal();
    }

    /** @return why the server's default storage takes no dump now (none set, or the set one is gone), else null */
    public static @Nullable Microcopy defaultTargetRefusal() {
        String name = configuredTargetName();
        if (name == null) {
            return HohenheimMicrocopy.DATABASE.of("back_up_no_target");
        }
        return targetRow(name) == null
            ? HohenheimMicrocopy.DATABASE.of("back_up_target_missing").withArg("target", name) : null;
    }

    /** @return the backup target under the name, read past any query cache: a delete may just have removed it */
    public static @Nullable Row targetRow(@NonNull String name) {
        return Models.get(BackupTargetModel.class).find().noCache().where(BackupTargetModel.NAME.eq(name)).first();
    }

    /**
     * @return where the database's dumps go: the storage it chose for itself, else the one the server's setting names
     * @throws IOException naming the setting when no target is set or the named one does not exist, or naming the
     *                     database when the storage it chose is gone
     */
    private static @NonNull Destination requireDestination(@NonNull Row database) throws IOException {
        Integer own = database.get(DatabaseModel.BACKUP_TARGET_ID);
        if (own != null) {
            Row row = Models.get(BackupTargetModel.class).findById(own);
            if (row == null) {
                throw new IOException("The storage database '" + database.get(DatabaseModel.NAME)
                    + "' chose for its dumps (id " + own + ") does not exist");
            }
            return new Destination(own, String.valueOf((Object) row.get(BackupTargetModel.NAME)),
                BackupStorages.of(row));
        }
        String name = configuredTargetName();
        if (name == null) {
            throw new IOException("No backup target is set for managed-database dumps: set "
                + HohenheimSettings.Database.BACKUP_TARGET.getPath() + " to the name of a backup target (a filesystem"
                + " target keeps the dumps on this machine)");
        }
        Row row = targetRow(name);
        if (row == null) {
            throw new IOException("Setting " + HohenheimSettings.Database.BACKUP_TARGET.getPath()
                + " names backup target '" + name + "', which does not exist");
        }
        return new Destination(row.get(BackupTargetModel.ID), name, BackupStorages.of(row));
    }

    /**
     * Dumps one database, compresses and encrypts the dump, stores it on the target and verifies it there, then prunes
     * the database's older dumps to the retention setting, all holding the database's {@link DatabaseContentLock};
     * refused at once while another dump or restore of it runs.
     *
     * @return the COMPLETE ledger row
     * @throws IOException when the target is unset or unhealthy or has no room for the dump, or the staging, the dump,
     *                     the upload or the verification fails; the row stays FAILED and no artifact stays behind
     */
    public static @NonNull Row backUp(@NonNull DatabaseService service, @NonNull String name) throws IOException {
        return backUp(service, name, InstanceOperationLock.Contention.REFUSE);
    }

    /**
     * {@link #backUp(DatabaseService, String)}, meeting a running dump or restore of the database as
     * {@code contention} says (the engine instance's claim too).
     *
     * @throws DomainRefusal {@code database_busy} when the content lease stayed taken for the whole wait
     */
    public static @NonNull Row backUp(@NonNull DatabaseService service, @NonNull String name,
                                      InstanceOperationLock.@NonNull Contention contention) throws IOException {
        Row database = Models.get(DatabaseModel.class).findByName(name);
        if (database == null) {
            throw new IOException("No managed database named '" + name + "'");
        }
        return DatabaseContentLock.exclusive(database.get(DatabaseModel.ID), contention,
            () -> backUpHeld(service, database, contention));
    }

    private static @NonNull Row backUpHeld(@NonNull DatabaseService service, @NonNull Row database,
                                           InstanceOperationLock.@NonNull Contention contention) throws IOException {
        String name = database.get(DatabaseModel.NAME);
        Destination destination = requireDestination(database);
        StorageAdapter target = destination.target();
        // Usable BEFORE the dump: a dead storage must not cost the engine a dump nobody can keep.
        BackupStorages.requireUsable(target);

        DatabaseDumpModel dumps = Models.get(DatabaseDumpModel.class);
        Row dump = dumps.createEmptyRow();
        Integer databaseId = database.get(DatabaseModel.ID);
        dump.set(DatabaseDumpModel.DATABASE_ID, databaseId);
        dump.set(DatabaseDumpModel.DATABASE_NAME, name);
        dump.set(DatabaseDumpModel.ENGINE, database.get(DatabaseModel.ENGINE));
        dump.set(DatabaseDumpModel.IMAGE, servingImage(database));
        dump.set(DatabaseDumpModel.DB_NAME, database.get(DatabaseModel.DB_NAME));
        dump.set(DatabaseDumpModel.TARGET_ID, destination.targetId());
        dump.set(DatabaseDumpModel.STATUS, BackupStatus.UPLOADING.key());
        dumps.save(dump);

        // AIDEV-NOTE: everything after the UPLOADING row is inside the try, the staging directory too, so every
        // failure settles the row FAILED instead of leaving it uploading until a restart.
        Path staging = null;
        String key = null;
        try {
            staging = stagingDirectory("dump-");
            Stored previous = newest(databaseId);
            long previousBytes = previous == null ? 0 : previous.bytes();
            // Estimated from the previous artifact: the target gets about as much again, and the staging disk holds
            // the plain dump and its compressed copy, at least twice that. The dump's own write keeps the staging
            // reserve exactly (ReservedDiskOutput); the encryption and the upload are judged on the real sizes.
            requireTargetRoom(target, name, previousBytes);
            requireRoom(staging, name, Math.multiplyExact(previousBytes, 2));
            String stamp = UtcStamp.now();
            Path plain;
            try {
                plain = service.backupToFile(name, staging, stamp, contention);
            } catch (ManagedDatabase.DumpEnded ended) {
                throw dumpEnded(database, ended);
            }
            DurableFiles.restrictToOwner(plain);
            String extension = plain.getFileName().toString().substring(stamp.length());
            // AIDEV-NOTE: the controller token leads (a target is shared infrastructure) and the row id is in the
            // key, so two dumps inside one second never write one artifact: the InstanceBackups key rule.
            key = ControllerIdentity.token() + "/database-" + name + "/" + stamp + "-"
                + dump.get(DatabaseDumpModel.ID) + extension + ENCRYPTED_SUFFIX;
            Path encrypted = staging.resolve("dump" + ENCRYPTED_SUFFIX);
            requireRoom(staging, name, Files.size(plain));
            BackupCipher.encryptDeflated(MAGIC_DEFLATED, plain, encrypted, FieldEncryption.requireKeyring());
            DurableFiles.restrictToOwner(encrypted);
            Files.delete(plain);
            String localSha = SecureTokens.sha256Hex(encrypted);
            long size = Files.size(encrypted);
            requireTargetRoom(target, name, size);
            dump.set(DatabaseDumpModel.REMOTE_KEY, key);
            dumps.saveWritten(dump);
            BackupStorages.store(target, key, encrypted);
            String storedSha = BackupStorages.storedSha256(target, key);
            if (!storedSha.equals(localSha)) {
                throw new IOException("Stored dump does not match what was uploaded (local sha256 " + localSha
                    + ", target holds " + storedSha + ")");
            }
            dump.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
            dump.set(DatabaseDumpModel.SHA256, storedSha);
            dump.set(DatabaseDumpModel.SIZE_BYTES, size);
            dumps.saveWritten(dump);
        } catch (IOException | RuntimeException failed) {
            if (key != null) {
                try {
                    BackupStorages.delete(target, key);
                } catch (IOException | RuntimeException cleanupFailed) {
                    Blast.log("DUMP: could not remove partial artifact", key, ":",
                        HohenheimViolations.reasonOf(cleanupFailed));
                }
            }
            try {
                dump.set(DatabaseDumpModel.STATUS, BackupStatus.FAILED.key());
                dump.set(DatabaseDumpModel.ERROR, HohenheimViolations.reasonOf(failed));
                dumps.saveWritten(dump);
            } catch (RuntimeException unrecorded) {
                // The dump's own failure is the one the caller reads; the boot settle ends the row.
                failed.addSuppressed(unrecorded);
                Blast.log("DUMP: could not record the failure of dump", dump.get(DatabaseDumpModel.ID), ":",
                    HohenheimViolations.reasonOf(unrecorded));
            }
            throw failed;
        } finally {
            FileTrees.deleteQuietly(staging);
        }
        if (databaseId != null) {
            // Its own number kept when it chose one, else the server's.
            RETENTION.sweep(databaseId, database.get(DatabaseModel.DUMPS_KEPT), DatabaseBackups::delete);
        }
        Blast.log("DUMP: database", name, "stored on target", destination.name(), "as", key);
        return dump;
    }

    /** The image the database's engine runs, which a restore into a new database runs again. */
    private static @NonNull String servingImage(@NonNull Row database) {
        return EngineHost.serving(database).resolvedImage();
    }

    /**
     * What a dump leaves free on its staging disk at the least: the disk the engines' data lives on, often; an app's
     * backup keeps the same reserve free on its own staging disk.
     */
    public static final long DUMP_FREE_RESERVE_BYTES = 2L * 1024 * 1024 * 1024;

    /**
     * Refuses a dump step its staging disk has no room for: {@code bytes} plus {@link #DUMP_FREE_RESERVE_BYTES} must
     * be free there.
     *
     * AIDEV-NOTE: on Robbedoes (2026-10-30) a 5 GB mongo dump filled the disk every night and finally took the shared
     * engine down with it; a refusal here costs one night's dump of one database, in words, and nothing else. Asked
     * twice: before the dump, with twice the previous artifact as its estimate (a database never dumped is judged by the
     * reserve alone), and before the encryption, with the plain dump's real size (the compressed copy is never larger,
     * but for zlib's few bytes of framing). The target's own room is {@link #requireTargetRoom}'s.
     *
     * @throws DumpOverCap naming what is free and what was needed
     */
    private static void requireRoom(@NonNull Path staging, @NonNull String name, long bytes) throws IOException {
        judgeRoom(name, Files.getFileStore(staging).getUsableSpace(), bytes);
    }

    /**
     * The DECISION half of {@link #requireRoom}, reachable without a disk to measure.
     *
     * @param bytes what the step writes, before the reserve
     * @throws DumpOverCap naming what is free and what was needed
     */
    public static void judgeRoom(@NonNull String name, long freeBytes, long bytes) throws IOException {
        long needed = Math.addExact(bytes, DUMP_FREE_RESERVE_BYTES);
        if (freeBytes < needed) {
            throw DumpOverCap.noRoom(name, freeBytes, needed);
        }
    }

    /**
     * Refuses a dump its storage has no room for: {@code bytes} plus {@link #DUMP_FREE_RESERVE_BYTES} must be free
     * there, so a storage on the disk the engines live on never fills it. A storage that cannot tell its room (an S3
     * store) is judged by nothing here: its own refusal of a put is the answer then.
     *
     * @throws DumpOverCap naming what the storage has free and what was needed
     */
    private static void requireTargetRoom(@NonNull StorageAdapter target, @NonNull String name, long bytes)
            throws IOException {
        Optional<Long> free = BackupStorages.freeBytes(target);
        if (free.isPresent()) {
            judgeTargetRoom(name, free.get(), bytes);
        }
    }

    /**
     * The DECISION half of {@link #requireTargetRoom}, reachable without a target to measure.
     *
     * @param bytes what the dump stores there, before the reserve
     * @throws DumpOverCap naming what is free and what was needed
     */
    public static void judgeTargetRoom(@NonNull String name, long freeBytes, long bytes) throws IOException {
        long needed = Math.addExact(bytes, DUMP_FREE_RESERVE_BYTES);
        if (freeBytes < needed) {
            throw DumpOverCap.noTargetRoom(name, freeBytes, needed);
        }
    }

    /**
     * A dump its engine ended under it, in words naming the record serving it, never "(exit 128): " (R10 Q5); the
     * engine's exit goes to the log.
     */
    private static @NonNull Violations dumpEnded(@NonNull Row database, ManagedDatabase.@NonNull DumpEnded ended) {
        Blast.log("DUMP:", ended.getMessage());
        EngineHost host = EngineHost.serving(database);
        Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_dump_ended")
            .withArg("name", String.valueOf((Object) database.get(DatabaseModel.NAME)))
            .withArg("server", new OwnedInstances.Known(host.ownerModel(), host.ownerId(), host.name()).said()));
        refused.initCause(ended);
        return refused;
    }

    /**
     * {@link #backUp}, where a failure is logged and raised as the {@code BACKUP_FAILED} alert instead of thrown: one
     * database's failure never costs another its backup.
     *
     * AIDEV-NOTE: the catch is Exception, not IOException. The 2026-08-31 incident was an OutOfMemoryError from the
     * then-buffered dump aborting the whole nightly loop; the dump now streams (ManagedDatabase.backupToFile), so no
     * Error is expected here, and an Error that still occurs fails its caller loudly.
     *
     * @return null when the dump was stored, else the failure in one line
     */
    public static @Nullable String backUpOrAlert(@NonNull DatabaseService service, @NonNull String name,
                                                 InstanceOperationLock.@NonNull Contention contention) {
        try {
            backUp(service, name, contention);
            return null;
        } catch (Exception e) {
            alert(name, e);
            return name + ": " + e.getMessage();
        }
    }

    /** Logs a failed dump and sends its alert, in the refusal's own words where it carries them. */
    private static void alert(@NonNull String name, @NonNull Exception e) {
        Blast.log("BACKUP: database", name, "failed:", e.getMessage());
        // A refusal carrying the operator's words (the dump cap, its sizes worded; a dump its engine ended) is read in
        // them.
        Microcopy words = DumpOverCap.wordsOf(e);
        if (words == null && e instanceof Violations refused && !refused.isEmpty()) {
            words = refused.all().getFirst().message();
        }
        Microcopy body = HohenheimMicrocopy.ALERT.of("database_backup_failed_body").withArg("name", name);
        Alerts.trySend(NotificationEvents.BACKUP_FAILED, Alerts.about(DatabaseModel.MODEL_ID, name),
            HohenheimMicrocopy.ALERT.of("database_backup_failed_subject").withArg("name", name),
            words != null ? body.withArg("reason", words) : body.withArg("reason", String.valueOf(e.getMessage())));
    }

    /**
     * "Back up now", run by its background operation: refused while a dump or restore of the database runs, else
     * {@link #backUp}; a failure is alerted as the nightly one is and fails the run in its words.
     *
     * @return the COMPLETE ledger row
     * @throws DomainRefusal {@code database_busy} while a dump or restore of it runs
     * @throws Violations    {@code database_back_up_failed} naming why the dump was not stored
     */
    public static @NonNull Row backUpNow(@NonNull Row database) {
        DatabaseContentLock.requireIdle(database.get(DatabaseModel.ID));
        String name = database.get(DatabaseModel.NAME);
        try {
            return backUp(new DatabaseService(), name, InstanceOperationLock.Contention.REFUSE);
        } catch (IOException | RuntimeException failed) {
            if (failed instanceof DomainRefusal || failed instanceof Violations) {
                throw (RuntimeException) failed;
            }
            alert(name, failed);
            Microcopy words = DumpOverCap.wordsOf(failed);
            throw Violations.ofForm(words != null ? words : HohenheimMicrocopy.VIOLATIONS.of("database_back_up_failed")
                .withArg("name", name).withArg("reason", HohenheimViolations.reasonOf(failed)));
        }
    }

    /** @return one database's complete dumps, newest first (by id: two dumps inside one second share a moment) */
    public static @NonNull List<Stored> stored(@Nullable Integer databaseId) {
        if (databaseId == null) {
            return List.of();
        }
        List<Stored> dumps = new ArrayList<>();
        for (Row dump : completeNewestFirst().where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).all()) {
            dumps.add(Stored.of(dump));
        }
        return List.copyOf(dumps);
    }

    /** @return the newest complete dump, or null when there is none */
    public static @Nullable Stored newest(@Nullable Integer databaseId) {
        return databaseId == null ? null : newestOf(List.of(databaseId)).get(databaseId);
    }

    /** @return each listed database's newest complete dump, in one read; a database without one is absent */
    public static @NonNull Map<Integer, Stored> newestOf(@NonNull Collection<Integer> databaseIds) {
        Map<Integer, Stored> newest = new HashMap<>();
        for (Map.Entry<Integer, Row> first : completeNewestFirst().firstOfEach(DatabaseDumpModel.DATABASE_ID,
                databaseIds).entrySet()) {
            newest.put(first.getKey(), Stored.of(first.getValue()));
        }
        return newest;
    }

    /** @return each listed database's newest dump row whatever its status, in one read; one without any is absent */
    public static @NonNull Map<Integer, Row> latestAttemptOf(@NonNull Collection<Integer> databaseIds) {
        return Models.get(DatabaseDumpModel.class).find().orderBy(DatabaseDumpModel.ID, SortOrder.DESC)
            .firstOfEach(DatabaseDumpModel.DATABASE_ID, databaseIds);
    }

    private static @NonNull QueryBuilder<Row> completeNewestFirst() {
        return Models.get(DatabaseDumpModel.class).find()
            .where(DatabaseDumpModel.STATUS.eq(BackupStatus.COMPLETE.key()))
            .orderBy(DatabaseDumpModel.ID, SortOrder.DESC);
    }

    /**
     * Downloads a complete dump into {@code workDir}, re-hashes it against its row, decrypts it and inflates it (a dump
     * written before compression is only decrypted: its magic says which).
     *
     * @return the verified plaintext dump; the caller deletes {@code workDir}
     * @throws IOException naming why the dump cannot be used: not complete, missing on its target, its checksum,
     *                     its magic or its GCM tag not matching
     */
    public static @NonNull Path fetchVerified(@NonNull Row dump, @NonNull Path workDir) throws IOException {
        String key = dump.get(DatabaseDumpModel.REMOTE_KEY);
        if (!DatabaseDumpModel.isRestorable(dump) || key == null || !key.endsWith(ENCRYPTED_SUFFIX)) {
            throw new IOException("Dump " + dump.get(DatabaseDumpModel.ID) + " is not complete");
        }
        StorageAdapter target;
        try {
            target = BackupStorages.forTarget(dump.get(DatabaseDumpModel.TARGET_ID));
        } catch (Violations unavailable) {
            throw new IOException("The backup target of dump " + dump.get(DatabaseDumpModel.ID)
                + " is unavailable: " + HohenheimViolations.reasonOf(unavailable), unavailable);
        }
        Files.createDirectories(workDir);
        Path encrypted = workDir.resolve("dump" + ENCRYPTED_SUFFIX);
        if (!BackupStorages.exists(target, key)) {
            throw new IOException("The stored dump " + key + " is missing on its backup target");
        }
        BackupStorages.retrieve(target, key, encrypted);
        DurableFiles.restrictToOwner(encrypted);
        String sha = SecureTokens.sha256Hex(encrypted);
        if (!sha.equals(dump.get(DatabaseDumpModel.SHA256))) {
            throw new IOException("The stored dump " + key + " does not match its recorded checksum (recorded sha256 "
                + dump.get(DatabaseDumpModel.SHA256) + ", found " + sha + "); it is refused whole");
        }
        String plainName = key.substring(key.lastIndexOf('/') + 1, key.length() - ENCRYPTED_SUFFIX.length());
        Path plain = workDir.resolve(plainName);
        // Created owner-only and empty before a byte is decrypted into it.
        Files.deleteIfExists(plain);
        Files.createFile(plain);
        DurableFiles.restrictToOwner(plain);
        if (Arrays.equals(BackupCipher.readMagic(encrypted, MAGIC_PLAIN.length), MAGIC_PLAIN)) {
            BackupCipher.decrypt(MAGIC_PLAIN, encrypted, plain, FieldEncryption.requireKeyring());
        } else {
            // Anything else must be the compressed form: a foreign magic is refused by the cipher, naming it.
            BackupCipher.decryptInflated(MAGIC_DEFLATED, encrypted, plain, FieldEncryption.requireKeyring());
        }
        Files.delete(encrypted);
        return plain;
    }

    /**
     * Removes a dump's artifact from its target, then its row ({@link UploadLedger#delete(Row)}).
     *
     * @throws Violations {@code backup_delete_failed} when the target cannot be reached; the row stays
     */
    public static void delete(@NonNull Row dump) {
        LEDGER.delete(dump);
    }

    /**
     * Boot recovery: settles every dump a killed controller left uploading ({@link UploadLedger}) and sweeps what it
     * left in the staging area.
     */
    public static void recoverInterrupted() {
        LEDGER.settleInterrupted();
        sweepStaging();
    }

    /**
     * Removes every staging entry a previous process wrote: a controller killed between a dump's or a restore's
     * staging and its finally block leaves a PLAINTEXT dump there.
     *
     * AIDEV-NOTE: an entry this process wrote is skipped ({@link BootSettle}): the sweep runs off the boot thread, so
     * a dump started right after boot may already stage, and no work of an earlier process can still own one.
     */
    static void sweepStaging() {
        sweepLeftovers(stagingRoot(), "");
    }

    /**
     * {@link #sweepStaging}'s one sweep over any staging root: every entry under {@code root} whose name starts with
     * {@code prefix} that a previous process wrote is removed (a move between servers sweeps its own this way).
     */
    public static void sweepLeftovers(@NonNull Path root, @NonNull String prefix) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> entries;
        try (Stream<Path> listed = Files.list(root)) {
            entries = listed.filter(entry -> entry.getFileName().toString().startsWith(prefix)).toList();
        } catch (IOException | UncheckedIOException unreadable) {
            Blast.log("STAGING: could not read the staging area", root, ":", unreadable.getMessage());
            return;
        }
        for (Path entry : entries) {
            Instant written;
            try {
                written = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toInstant();
            } catch (IOException unreadable) {
                written = null;
            }
            if (BootSettle.writtenByThisProcess(written)) {
                continue;
            }
            String leftover = "";
            try {
                FileTrees.delete(entry);
            } catch (IOException failed) {
                leftover = "- not fully removed: " + failed.getMessage();
            }
            Blast.log("STAGING: swept staging entry", entry, "an earlier process left", leftover);
        }
    }

    /** @return the {@code database.backup_path} directory, as every reader of that setting resolves it */
    public static @NonNull Path backupRoot() {
        return Path.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_PATH));
    }

    /** @return where dumps are staged before upload; never a resting place */
    public static @NonNull Path stagingRoot() {
        return backupRoot().resolve(STAGING_SUBDIRECTORY);
    }

    /**
     * Creates a fresh directory under the staging root, both owner-only: a plaintext dump passes through it.
     *
     * @return the new directory; the caller deletes it
     * @throws IOException   when the root or the directory cannot be made
     * @throws DomainRefusal {@code database_staging_unsafe} naming the directory and why when it is not a directory of
     *                       its own or cannot be narrowed to its owner; nothing is staged in it
     */
    public static @NonNull Path stagingDirectory(@NonNull String prefix) throws IOException {
        Path root = stagingRoot();
        Files.createDirectories(root);
        restrictToOwner(root);
        return ownerOnlyDirectory(root, prefix);
    }

    /**
     * Creates a fresh owner-only directory under {@code root} (made when missing, left as it is): the narrowing a dump's
     * staging gets, for any plaintext that passes through a staging area (a move between servers' archive).
     *
     * @return the new directory, its name starting with {@code prefix}; the caller deletes it
     * @throws IOException   when the root or the directory cannot be made
     * @throws DomainRefusal {@code database_staging_unsafe} when it cannot be narrowed to its owner; it is removed
     */
    public static @NonNull Path ownerOnlyDirectory(@NonNull Path root, @NonNull String prefix) throws IOException {
        Files.createDirectories(root);
        Path job = Files.createTempDirectory(root, prefix);
        try {
            restrictToOwner(job);
        } catch (DomainRefusal unsafe) {
            FileTrees.deleteQuietly(job);
            throw unsafe;
        }
        return job;
    }

    /**
     * Narrows a staging directory to its owner and reads it back ({@link DurableFiles#restrictDirectoryToOwner}),
     * refusing when it cannot be.
     *
     * AIDEV-NOTE: fail CLOSED, a non-POSIX filesystem included: a dump or restore never writes plaintext into a
     * directory others may enter. The framework refuses a symbolic link before anything follows it, so a planted link
     * can never redirect the narrowing (or the plaintext) to another directory.
     *
     * @throws DomainRefusal {@code database_staging_unsafe} naming the directory and why
     */
    private static void restrictToOwner(@NonNull Path directory) {
        String why;
        try {
            if (!DurableFiles.restrictDirectoryToOwner(directory)) {
                why = "its filesystem refused owner-only permissions or keeps none";
            } else if (!Files.isWritable(directory)) {
                // Owner-only is no group or other bit; a directory its owner cannot write in is no staging area.
                why = "its owner cannot write in it";
            } else {
                return;
            }
        } catch (UncheckedIOException | SecurityException failed) {
            why = HohenheimViolations.reasonOf(failed);
        }
        throw new DomainRefusal(HohenheimRefusalReason.DATABASE_STAGING_UNSAFE,
            "the dump staging directory " + directory + " cannot be restricted to its owner: " + why,
            HohenheimMicrocopy.VIOLATIONS.of("database_staging_unsafe_detail")
                .withArg("path", directory.toString()).withArg("reason", why));
    }
}
