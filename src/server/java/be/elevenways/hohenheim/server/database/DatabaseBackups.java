package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.UploadLedger;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgDumps;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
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
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.DurableFiles;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The stored dumps of managed databases: every dump (the nightly task, "Back up now", an in-place restore's
 * pre-restore backup) is compressed and encrypted with the field-encryption keyring as the engine writes it, into ONE
 * staged file ({@link DumpForm#sealed}), stored on THE backup target the {@code database.backup_target} setting names,
 * and recorded as a {@link DatabaseDumpModel} row a restore lists.
 *
 * AIDEV-NOTE: the target is the ONE path a dump takes. The local directory that used to be the record is now only
 * the staging area: owner-only, each dump's or restore's directory deleted in a finally block, and swept at boot
 * ({@link #recoverInterrupted}) of whatever a killed controller left there; a filesystem target is how a dump stays
 * on this machine. A row goes
 * COMPLETE only after the target re-hashed the committed artifact and the hash matched the uploaded bytes, the
 * InstanceBackups rule, and a restore re-hashes what it downloads against that row before it decrypts.
 *
 * AIDEV-NOTE: the staging disk is CHOSEN for each dump or restore ({@link #stagingDirectory}): the configured staging
 * root or the staging folder of a storage area of this machine, whichever disk has the most free space (Feeny
 * 2026-12-06: the configured root sat on a root filesystem with 29 GB free beside areas with 98 and 158 GB). A dump is
 * staged once, compressed and encrypted, never as a plain dump beside its compressed copy. It is staged rather than
 * written straight to the target so the target is judged on the real size before a byte lands there, a failed dump
 * never leaves a partial artifact on it, the staged file's hash is compared with the target's own, and a storage that
 * needs a known length (S3, SFTP) takes it as every other does.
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

    /** The magic of a dump zlib-compressed before its encryption ({@link BackupCipher#encryptDeflatedTo}). */
    static final byte[] MAGIC_DEFLATED = {'H', 'D', 'B', '2'};

    /** The suffix of an encrypted dump's key, after the engine's own extension. */
    static final String ENCRYPTED_SUFFIX = ".hdb";

    /** Subdirectory of the backup path dumps are staged in before upload, never kept. */
    public static final String STAGING_SUBDIRECTORY = "database-staging";

    /**
     * Subdirectory of a storage area's staging folder an app's backups and restores do their work in (a guest's export
     * and disks), never kept: AreaStorages.workRootOf picks it for a storage on that area.
     */
    public static final String WORK_SUBDIRECTORY = "backup-work";

    private static final Retention.InstanceCaptures RETENTION = new Retention.InstanceCaptures(
        DatabaseDumpModel.class, DatabaseDumpModel.ID, DatabaseDumpModel.DATABASE_ID, DatabaseDumpModel.STATUS,
        BackupStatus.COMPLETE.key(), HohenheimSettings.Database.BACKUP_RETENTION, "DUMP");

    private static final UploadLedger LEDGER = new UploadLedger(DatabaseDumpModel.class, DatabaseDumpModel.ID,
        DatabaseDumpModel.TARGET_ID,
        DatabaseDumpModel.STATUS, DatabaseDumpModel.REMOTE_KEY, DatabaseDumpModel.ERROR,
        DatabaseDumpModel.SHA256,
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

    /** The resolved destination of the dumps: its record and its name; a storage keeping files opens through it. */
    private record Destination(int targetId, @NonNull String name, @NonNull Row row) {}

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
                throw BackupStorages.Failure.notSet(HohenheimMicrocopy.DATABASE.of("back_up_own_target_missing"));
            }
            return new Destination(own, String.valueOf((Object) row.get(BackupTargetModel.NAME)), row);
        }
        String name = configuredTargetName();
        if (name == null) {
            throw BackupStorages.Failure.notSet(HohenheimMicrocopy.VIOLATIONS.of("database_backup_target_required")
                .withArg("setting", HohenheimSettings.Database.BACKUP_TARGET.getPath()));
        }
        Row row = targetRow(name);
        if (row == null) {
            throw BackupStorages.Failure.notSet(HohenheimMicrocopy.DATABASE.of("back_up_target_missing")
                .withArg("target", name));
        }
        return new Destination(row.get(BackupTargetModel.ID), name, row);
    }

    /**
     * Dumps one database, compressed and encrypted as it streams into one staged file on the disk with the most room,
     * stores it on the target and verifies it there, then prunes the database's older dumps to the retention setting,
     * all holding the database's {@link DatabaseContentLock}; refused at once while another dump or restore of it runs.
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
            () -> backUpHeld(service, requireCurrent(database), contention));
    }

    /** A name can be reused while a restore is staging or a nightly dump waits for the original record's lease. */
    static @NonNull Row requireCurrent(@NonNull Row expected) {
        int id = expected.get(DatabaseModel.ID);
        if (!DatabaseContentLock.isHeldHere(id)) {
            throw new IllegalStateException("Missing database content lease for " + id);
        }
        Row live = Models.get(DatabaseModel.class).find().noCache().where(DatabaseModel.ID.eq(id)).first();
        if (live == null || !Objects.equals(expected.get(DatabaseModel.NAME), live.get(DatabaseModel.NAME))
                || !Objects.equals(expected.get(DatabaseModel.ENGINE), live.get(DatabaseModel.ENGINE))
                || !Objects.equals(expected.get(DatabaseModel.DB_NAME), live.get(DatabaseModel.DB_NAME))
                || !Objects.equals(expected.get(DatabaseModel.ENGINE_ID), live.get(DatabaseModel.ENGINE_ID))
                || DatabaseModel.isShared(expected) != DatabaseModel.isShared(live)
                || Boolean.TRUE.equals(expected.get(DatabaseModel.EPHEMERAL))
                    != Boolean.TRUE.equals(live.get(DatabaseModel.EPHEMERAL))
                || !Objects.equals(expected.get(DatabaseModel.HOST_ID), live.get(DatabaseModel.HOST_ID))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_target_changed"));
        }
        return live;
    }

    static @NonNull Row backUpHeld(@NonNull DatabaseService service, @NonNull Row database,
                                   InstanceOperationLock.@NonNull Contention contention) throws IOException {
        String name = database.get(DatabaseModel.NAME);
        Destination destination = requireDestination(database);
        if (BorgBackups.isBorg(destination.row())) {
            return backUpToRepository(service, database, destination, contention);
        }
        StorageAdapter target = BackupStorages.of(destination.row());
        // Usable BEFORE the dump: a dead storage must not cost the engine a dump nobody can keep.
        BackupStorages.requireUsable(target);
        // It is open: a dump an earlier process left there while it was closed is settled now (UploadLedger).
        LEDGER.settleOpened(destination.targetId(), target);

        DatabaseDumpModel dumps = Models.get(DatabaseDumpModel.class);
        Row dump = newDump(database, destination);
        Integer databaseId = database.get(DatabaseModel.ID);

        // AIDEV-NOTE: everything after the UPLOADING row is inside the try, the staging directory too, so every
        // failure settles the row FAILED instead of leaving it uploading until a restart.
        Path staging = null;
        String key = null;
        boolean sending = false;
        try {
            staging = stagingDirectory("dump-");
            Stored previous = newest(databaseId);
            long previousBytes = previous == null ? 0 : previous.bytes();
            // Estimated from the previous artifact, compressed and encrypted as this one is: the target gets about as
            // much again, and the staging disk holds just that, no plain dump beside it. The dump's own write keeps
            // the staging reserve exactly (ReservedDiskOutput); the upload is judged on the real size.
            requireTargetRoom(target, name, previousBytes);
            requireRoom(staging, name, previousBytes);
            String stamp = UtcStamp.now();
            Path sealed;
            try {
                sealed = service.backupToFile(database, staging, stamp, contention,
                    DumpForm.sealed(BackupKeys.of(FieldEncryption.requireKeyring())));
            } catch (ManagedDatabase.DumpEnded ended) {
                throw dumpEnded(database, ended);
            }
            DurableFiles.restrictToOwner(sealed);
            // The engine's extension, then the sealed form's: ".sql.hdb".
            String extension = sealed.getFileName().toString().substring(stamp.length());
            // AIDEV-NOTE: the controller token leads (a target is shared infrastructure) and the row id is in the
            // key, so two dumps inside one second never write one artifact: the InstanceBackups key rule.
            key = ControllerIdentity.token() + "/database-" + name + "/" + stamp + "-"
                + dump.get(DatabaseDumpModel.ID) + extension;
            String localSha = SecureTokens.sha256Hex(sealed);
            long size = Files.size(sealed);
            requireTargetRoom(target, name, size);
            dump.set(DatabaseDumpModel.REMOTE_KEY, key);
            // Before it is sent: whatever ends this process or the storage meanwhile, what lies there can be judged.
            dump.set(DatabaseDumpModel.SHA256, localSha);
            dump.set(DatabaseDumpModel.SIZE_BYTES, size);
            dumps.saveWritten(dump);
            sending = true;
            BackupStorages.store(target, key, sealed);
            String storedSha = BackupStorages.storedSha256(target, key);
            if (!storedSha.equals(localSha)) {
                throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("database_dump_failed_check"));
            }
            dump.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
            dumps.saveWritten(dump);
        } catch (IOException | RuntimeException failed) {
            if (sending && BackupStorages.Failure.unanswered(failed)) {
                // Nobody could look: the dump stays where it may lie, and is judged once its storage answers.
                Microcopy waits = UploadLedger.uncheckedWords(destination.targetId());
                dump.set(DatabaseDumpModel.STATUS, BackupStatus.UNCHECKED.key());
                dump.set(DatabaseDumpModel.ERROR, StoredRefusalWords.line(waits));
                dumps.saveWritten(dump);
                throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "The storage stopped answering before "
                    + key + " was read back", waits);
            }
            if (key != null) {
                try {
                    BackupStorages.delete(target, key);
                    dump.set(DatabaseDumpModel.REMOTE_KEY, null);
                } catch (IOException | RuntimeException cleanupFailed) {
                    Blast.log("DUMP: could not remove partial artifact", key, ":",
                        causeText(databaseId, cleanupFailed));
                }
            }
            try {
                dump.set(DatabaseDumpModel.STATUS, BackupStatus.FAILED.key());
                // AIDEV-NOTE: plain text, as every build before 2026-12-12 stored and reads it (a rollback shows it
                // as it is): the real cause for administrators, redacted; a tenant reads failureOf's safe words.
                dump.set(DatabaseDumpModel.ERROR, causeText(databaseId, failed));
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
            // Its own number kept when it chose one, else the server's; a Borg repository's dumps keep by its rule.
            RETENTION.sweep(databaseId, database.get(DatabaseModel.DUMPS_KEPT), keepingFiles(),
                DatabaseBackups::delete);
        }
        Blast.log("DUMP: database", name, "stored on target", destination.name(), "as", key);
        return dump;
    }

    /** @return a dump's UPLOADING row on its destination, the database's facts copied onto it */
    private static @NonNull Row newDump(@NonNull Row database, @NonNull Destination destination) {
        DatabaseDumpModel dumps = Models.get(DatabaseDumpModel.class);
        Row dump = dumps.createEmptyRow();
        dump.set(DatabaseDumpModel.DATABASE_ID, database.get(DatabaseModel.ID));
        dump.set(DatabaseDumpModel.DATABASE_NAME, database.get(DatabaseModel.NAME));
        dump.set(DatabaseDumpModel.ENGINE, database.get(DatabaseModel.ENGINE));
        dump.set(DatabaseDumpModel.DATABASE_SERVER_ID, DatabaseModel.isShared(database)
            ? database.get(DatabaseModel.ENGINE_ID) : null);
        dump.set(DatabaseDumpModel.IMAGE, servingImage(database));
        dump.set(DatabaseDumpModel.DB_NAME, database.get(DatabaseModel.DB_NAME));
        dump.set(DatabaseDumpModel.TARGET_ID, destination.targetId());
        dump.set(DatabaseDumpModel.STATUS, BackupStatus.UPLOADING.key());
        dumps.save(dump);
        return dump;
    }

    /**
     * @return the dumps a count keeps: those made here, on storages that keep files; a Borg repository's own keep rule
     *         keeps its dumps (BorgDumps), and a found one is a person's to delete (FoundBackups)
     */
    private static @NonNull Criteria keepingFiles() {
        List<Integer> repositories = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find().all()) {
            if (BorgBackups.isBorg(storage)) {
                repositories.add(storage.get(BackupTargetModel.ID));
            }
        }
        Criteria made = DatabaseDumpModel.FOUND_AT.isNull();
        return repositories.isEmpty() ? made : Criteria.and(made, DatabaseDumpModel.TARGET_ID.notIn(repositories));
    }

    /**
     * {@link #backUpHeld} to a Borg repository (design BG0 module 5): the dump staged sealed as every dump is, then
     * verified whole (its plain bytes counted and hashed), then sent PLAIN as its own archive through BorgDumps, which
     * finds it again with its size before the row is COMPLETE and keeps what the storage keeps of this database.
     *
     * AIDEV-NOTE: plain, because Borg deduplicates what it reads: a compressed or encrypted dump shares nothing with the
     * one before it (measured, design BG0 1: 138 of 138 MB new gzipped, 33 of 79 MB plain). Borg encrypts and
     * compresses it itself. The plaintext is never on a disk: it streams from the sealed file into Borg.
     *
     * @throws BorgDumps.Unknown when the repository could not be read after Borg ended; the row stays sending, settled
     *                           by the next dump to the storage
     */
    private static @NonNull Row backUpToRepository(@NonNull DatabaseService service, @NonNull Row database,
                                                   @NonNull Destination destination,
                                                   InstanceOperationLock.@NonNull Contention contention)
            throws IOException {
        String name = database.get(DatabaseModel.NAME);
        Integer databaseId = database.get(DatabaseModel.ID);
        BorgBackups.Repository repository = BorgBackups.repositoryOf(destination.row(), HostModel.LOCAL_HOST_NAME);
        // Asked BEFORE the dump: a repository that does not answer costs the engine nothing and leaves no row.
        BorgBackups.requireAnswers(repository, name);
        Row dump = newDump(database, destination);
        int dumpId = dump.get(DatabaseDumpModel.ID);
        BorgDumps.making(dumpId);
        Path staging = null;
        try {
            staging = stagingDirectory("dump-");
            Stored previous = newest(databaseId);
            requireRoom(staging, name, previous == null ? 0 : previous.bytes());
            String stamp = UtcStamp.now();
            BackupKeys keys = BackupKeys.of(FieldEncryption.requireKeyring());
            Path sealed;
            try {
                sealed = service.backupToFile(database, staging, stamp, contention, DumpForm.sealed(keys));
            } catch (ManagedDatabase.DumpEnded ended) {
                throw dumpEnded(database, ended);
            }
            DurableFiles.restrictToOwner(sealed);
            // The engine's extension ("dump.sql"): the name the dump has in its archive.
            String extension = sealed.getFileName().toString().substring(stamp.length());
            String file = name + extension.substring(0, extension.length() - ENCRYPTED_SUFFIX.length());
            // Verified whole BEFORE a byte leaves: the plain bytes Borg is handed, counted and hashed.
            MessageDigest digest = SecureTokens.sha256();
            DumpSource.Sealed plain = DumpSource.Sealed.verified(sealed, keys, null,
                new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            Row stored = BorgDumps.send(repository, dump, file, plain.size(), SecureTokens.hex(digest.digest()),
                plain::open);
            Blast.log("DUMP: database", name, "stored in Borg repository", destination.name(), "as",
                stored.get(DatabaseDumpModel.REMOTE_KEY));
            return stored;
        } catch (BorgDumps.Unknown unknown) {
            // Neither made nor failed: it stays sending with why, and the next dump to the storage settles it.
            dump.set(DatabaseDumpModel.ERROR, causeText(databaseId, unknown));
            Models.get(DatabaseDumpModel.class).saveWrittenUnlessGone(dump);
            throw unknown;
        } catch (IOException | RuntimeException failed) {
            try {
                BorgDumps.fail(dump, causeText(databaseId, failed));
            } catch (RuntimeException unrecorded) {
                failed.addSuppressed(unrecorded);
                Blast.log("DUMP: could not record the failure of dump", dumpId, ":",
                    HohenheimViolations.reasonOf(unrecorded));
            }
            throw failed;
        } finally {
            FileTrees.deleteQuietly(staging);
            BorgDumps.made(dumpId);
        }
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
     * before the dump with the previous artifact as its estimate (a database never dumped is judged by the reserve
     * alone); the dump's write keeps the reserve as it goes ({@link ReservedDiskOutput}). The target's own room is
     * {@link #requireTargetRoom}'s.
     *
     * @throws DumpOverCap naming the staging folder, what is free and what was needed
     */
    private static void requireRoom(@NonNull Path staging, @NonNull String name, long bytes) throws IOException {
        judgeRoom(name, staging.toString(), Files.getFileStore(staging).getUsableSpace(), bytes);
    }

    /**
     * The DECISION half of {@link #requireRoom}, reachable without a disk to measure.
     *
     * @param folder the staging folder whose disk was measured
     * @param bytes  what the step writes, before the reserve
     * @throws DumpOverCap naming the folder, what is free and what was needed
     */
    public static void judgeRoom(@NonNull String name, @NonNull String folder, long freeBytes, long bytes)
            throws IOException {
        long needed = neededWhenShort(freeBytes, bytes);
        if (needed > 0) {
            throw DumpOverCap.noRoom(name, folder, freeBytes, needed);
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
        long needed = neededWhenShort(freeBytes, bytes);
        if (needed > 0) {
            throw DumpOverCap.noTargetRoom(name, freeBytes, needed);
        }
    }

    /** @return what a disk needs free for {@code bytes} and the reserve when it has less, else zero */
    private static long neededWhenShort(long freeBytes, long bytes) {
        long needed = Math.addExact(bytes, DUMP_FREE_RESERVE_BYTES);
        return freeBytes < needed ? needed : 0;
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
     * A database an unattended backup has no dump of yet. Its failure is logged and nobody is told: whoever asked
     * tries it once more or says how it ended ({@link #told}).
     *
     * @param name   the database's name
     * @param reason why, redacted, as an administrator reads it
     * @param line   the failure in one line that names the database
     * @param again  whether a second try can end otherwise ({@link #mayChange})
     * @param unknown whether its dump was sent and waits for its check, so it did not fail (yet)
     */
    public record Missed(@NonNull String name, @NonNull Microcopy reason, @NonNull String line, boolean again,
                         boolean unknown) {

        /**
         * Raises the {@code BACKUP_FAILED} alert: this is how the database's backup ended; none while that is not
         * known ({@link #unknown}), which the later look tells ({@link #settleSent}).
         *
         * @return {@link #line}
         */
        public @NonNull String told() {
            if (!this.unknown) {
                sendAlert(this.name, this.reason);
            }
            return this.line;
        }
    }

    /**
     * {@link #backUp}, where a failure is logged and answered instead of thrown: one database's failure never costs
     * another its backup.
     *
     * AIDEV-NOTE: the catch is Exception, not IOException. The 2026-08-31 incident was an OutOfMemoryError from the
     * then-buffered dump aborting the whole nightly loop; the dump now streams (ManagedDatabase.backupToFile), so no
     * Error is expected here, and an Error that still occurs fails its caller loudly.
     *
     * @return null when the dump was stored
     */
    public static @Nullable Missed attempt(@NonNull DatabaseService service, @NonNull String name,
                                           InstanceOperationLock.@NonNull Contention contention) {
        try {
            backUp(service, name, contention);
            return null;
        } catch (Exception e) {
            Microcopy reason = logged(name, e);
            boolean unknown = e instanceof DomainRefusal refused && refused.is(ZenitRefusalReason.OUTCOME_UNKNOWN);
            return new Missed(name, reason, name + ": " + HohenheimViolations.textOf(reason), !unknown && mayChange(e),
                unknown);
        }
    }

    /** An unanswered engine probe is a failed nightly backup, even though no dump could start. */
    public static @NonNull Missed unreachable(@NonNull String name) {
        return notServed(name, "database_unreachable");
    }

    /** An engine that is meant to run and does not is a failed nightly backup too, never a database left out. */
    public static @NonNull Missed notRunning(@NonNull String name) {
        return notServed(name, "database_not_running");
    }

    private static @NonNull Missed notServed(@NonNull String name, @NonNull String title) {
        Microcopy reason = HohenheimMicrocopy.ATTENTION_TITLE.of(title).withArg("name", name);
        String line = HohenheimViolations.textOf(reason);
        Blast.log("BACKUP: database", name, "failed:", line);
        return new Missed(name, reason, line, true, false);
    }

    /**
     * Whether trying a dump again can end otherwise, by the type of its failure alone, never by its words: something
     * outside Hohenheim failed or did not answer (the engine, its daemon, the storage), or other work held the
     * database. What stays as it is until somebody acts is not: a dump too large, a storage nobody set, a refusal.
     */
    private static boolean mayChange(@NonNull Exception failure) {
        if (DumpOverCap.wordsOf(failure) != null) {
            return false;
        }
        return switch (failure) {
            case BackupStorages.Failure storage -> !storage.lasting();
            case IOException outside -> true;
            case UncheckedIOException outside -> true;
            case DomainRefusal refused -> refused.reason().retriable();
            case Violations refused -> refused.getCause() instanceof ManagedDatabase.DumpEnded
                || InstanceOperationLock.refusedAsBusy(refused);
            default -> false;
        };
    }

    private static @NonNull Microcopy checkBackup() {
        return HohenheimMicrocopy.VIOLATIONS.of("database_backup_check");
    }

    /** The tenant's safe words for a failed attempt; an administrator reads {@link #causeOf}. */
    public static @NonNull Microcopy failureOf(@NonNull Row attempt) {
        Microcopy words = StoredRefusalWords.read(attempt.get(DatabaseDumpModel.ERROR));
        if (words == null || words.isLiteral()) return checkBackup();
        Microcopy storage = BackupStorages.knownProblem(words);
        if (storage != null) return storage;
        if (words.equals(HohenheimMicrocopy.VIOLATIONS.of("database_dump_failed_check"))) return words;
        if (words.filters().equals(checkBackup().filters())) {
            // The old names, paths and nested server labels are free text, not evidence of their origin.
            if (words.key().equals("database_dump_ended")) {
                return HohenheimMicrocopy.VIOLATIONS.of("database_dump_interrupted");
            }
            if (words.key().equals("database_staging_unsafe_detail")) {
                return HohenheimMicrocopy.VIOLATIONS.of("database_dump_permissions");
            }
        }
        return Objects.requireNonNullElseGet(DumpOverCap.stored(words), DatabaseBackups::checkBackup);
    }

    /** @return the real cause of a failed attempt as an administrator reads it, its stored text or words as they are */
    public static @NonNull Microcopy causeOf(@NonNull Row attempt) {
        String error = attempt.get(DatabaseDumpModel.ERROR);
        if (error == null || error.isBlank()) {
            return HohenheimMicrocopy.ATTENTION_DETAIL.of("last_run_failed");
        }
        Microcopy words = StoredRefusalWords.read(error);
        return words != null && !words.isLiteral() ? words : Microcopy.literal(error);
    }

    /**
     * The failure in its own words, as an administrator, the log and the alert read it: a refusal's words where it
     * carries them, its message otherwise, known secrets and credential shapes redacted (ConsoleRedaction).
     */
    private static @NonNull Microcopy cause(@Nullable Integer databaseId, @NonNull Exception failure) {
        Microcopy words = DumpOverCap.wordsOf(failure);
        if (words == null && failure instanceof Violations refused && !refused.isEmpty()) {
            words = refused.all().getFirst().message();
        }
        if (words == null && failure instanceof BackupStorages.Failure storage) {
            words = storage.words();
        }
        if (words == null) {
            return Microcopy.literal(causeText(databaseId, failure));
        }
        Microcopy redacted = ConsoleRedaction.redactWords(words, secretsOf(databaseId));
        return redacted != null ? redacted : checkBackup();
    }

    /** @return the failure's own message as the ledger stores it and the log prints it, redacted as {@link #cause} */
    private static @NonNull String causeText(@Nullable Integer databaseId, @NonNull Exception failure) {
        Microcopy redacted = ConsoleRedaction.redactWords(Microcopy.literal(ConsoleRedaction.withoutUrlCredentials(
            HohenheimViolations.reasonOf(failure))), secretsOf(databaseId));
        return redacted != null ? redacted.key() : HohenheimViolations.textOf(checkBackup());
    }

    private static ConsoleRedaction.@NonNull Secrets secretsOf(@Nullable Integer databaseId) {
        return databaseId == null ? ConsoleRedaction.Secrets.NONE
            : ConsoleRedaction.secretsOfOwner(DatabaseModel.MODEL_ID, databaseId);
    }

    /** Only classified problems can supply words to a receipt, a log, the ledger or an alert. */
    private static @NonNull Microcopy problem(@NonNull Exception failure) {
        Microcopy cap = DumpOverCap.wordsOf(failure);
        if (cap != null) return cap;
        if (failure instanceof BackupStorages.Failure storage) return storage.words();
        if (failure instanceof DomainRefusal refused && refused.is(HohenheimRefusalReason.DATABASE_STAGING_UNSAFE)) {
            return Objects.requireNonNull(refused.words());
        }
        if (failure instanceof Violations refused && !refused.isEmpty()
                && failure.getCause() instanceof ManagedDatabase.DumpEnded) {
            return refused.all().getFirst().message();
        }
        return checkBackup();
    }

    /** Logs a failed backup. @return its {@link #cause} */
    private static @NonNull Microcopy logged(@NonNull String name, @NonNull Exception failure) {
        Row database = Models.get(DatabaseModel.class).findByName(name);
        Microcopy cause = cause(database == null ? null : database.get(DatabaseModel.ID), failure);
        Blast.log("BACKUP: database", name, "failed:", HohenheimViolations.textOf(cause));
        return cause;
    }

    private static void sendAlert(@NonNull String name, @NonNull Microcopy reason) {
        Microcopy body = HohenheimMicrocopy.ALERT.of("database_backup_failed_body").withArg("name", name);
        Alerts.trySend(NotificationEvents.BACKUP_FAILED, Alerts.about(DatabaseModel.MODEL_ID, name),
            HohenheimMicrocopy.ALERT.of("database_backup_failed_subject").withArg("name", name),
            body.withArg("reason", reason));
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
            Microcopy cause = logged(name, failed);
            sendAlert(name, cause);
            // The run's starter may be a tenant: an operator reads the cause, a tenant the safe words.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_back_up_failed")
                .withArg("name", name).withArg("reason", TenantWrites.actsAsOperator() ? cause : problem(failed)));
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
        return Models.get(DatabaseDumpModel.class).find().orderBy(DatabaseDumpModel.CREATED_AT, SortOrder.DESC)
            .orderBy(DatabaseDumpModel.ID, SortOrder.DESC)
            .firstOfEach(DatabaseDumpModel.DATABASE_ID, databaseIds);
    }

    private static @NonNull QueryBuilder<Row> completeNewestFirst() {
        return Models.get(DatabaseDumpModel.class).find()
            .where(DatabaseDumpModel.STATUS.eq(BackupStatus.COMPLETE.key()))
            // By when it was made: a found one's record is younger than itself.
            .orderBy(DatabaseDumpModel.CREATED_AT, SortOrder.DESC)
            .orderBy(DatabaseDumpModel.ID, SortOrder.DESC);
    }

    /**
     * Downloads a complete dump's artifact into {@code workDir} and verifies it whole without writing a byte of its
     * plaintext ({@link DumpSource.Sealed#verified}): one read hashes it against its row, decrypts it to its GCM tag,
     * inflates it to the end of its compressed stream and hands its plain bytes to the engine's load scan
     * ({@link ManagedDatabase.Engine#loadScan}), counting the plain bytes a load is handed. A dump written in one pass
     * and one compressed from a plain file before are the same {@code HDB2} artifact.
     *
     * AIDEV-NOTE: the FIRST of a restore's two passes; the second streams the artifact again, decrypted and inflated,
     * into the engine's client ({@link DumpSource.Sealed}), and checks the tag again at its end before its last bytes
     * are handed on ({@link ExactLengthInput}). Nothing of a corrupt or tampered artifact reaches an engine: this pass
     * ends at its tag before a restore opens it again. Only the artifact is staged, judged against the staging disk's
     * room before it is fetched. A caller runs it before it takes the database's content lock.
     *
     * @return the verified dump, read from the artifact in {@code workDir}; the caller deletes {@code workDir}
     * @throws DumpOverCap     naming the staging folder when its disk has no room for the artifact and the reserve
     * @throws RestoreFailure  naming its checksum, GCM tag or compressed stream that did not hold, or a statement its
     *                         engine's load cannot hold
     * @throws IOException     naming why the dump cannot be used: not complete, missing on its target, its magic
     */
    public static DumpSource.@NonNull Sealed openVerified(@NonNull Row dump, @NonNull Path workDir)
            throws IOException {
        String key = dump.get(DatabaseDumpModel.REMOTE_KEY);
        Row storage = BorgDumps.storageOf(dump);
        boolean repository = BorgBackups.isBorg(storage);
        if (!DatabaseDumpModel.isRestorable(dump) || key == null || !repository && !key.endsWith(ENCRYPTED_SUFFIX)) {
            throw new IOException("Dump " + dump.get(DatabaseDumpModel.ID) + " is not complete");
        }
        StorageAdapter target = null;
        if (!repository) {
            try {
                target = BackupStorages.forTarget(dump.get(DatabaseDumpModel.TARGET_ID));
            } catch (Violations unavailable) {
                throw new BackupStorages.Failure(BackupStorages.unavailable());
            }
        }
        Files.createDirectories(workDir);
        restrictToOwner(workDir);
        Path encrypted = workDir.resolve("dump" + ENCRYPTED_SUFFIX);
        BackupKeys keys = BackupKeys.of(FieldEncryption.requireKeyring());
        String name = String.valueOf((Object) dump.get(DatabaseDumpModel.DATABASE_NAME));
        Long recordedBytes = dump.get(DatabaseDumpModel.SIZE_BYTES);
        String sha256;
        if (target == null) {
            // A Borg repository keeps the dump plain: it is read back out of it and sealed again as it streams, its
            // size and checksum compared with the row's before this pass reads a byte of it (BorgDumps.fetch).
            requireRoom(workDir, name, recordedBytes == null ? 0 : recordedBytes);
            DumpForm.sealed(keys).writeFile(encrypted, name, ManagedDatabase.DumpBound.ROOM,
                plain -> BorgDumps.fetch(dump, Objects.requireNonNull(storage), plain));
            sha256 = null;
        } else {
            if (!BackupStorages.exists(target, key)) {
                throw new BackupStorages.Failure(HohenheimMicrocopy.VIOLATIONS.of("database_dump_missing"));
            }
            requireRoom(workDir, name, recordedBytes == null ? 0 : recordedBytes);
            BackupStorages.retrieve(target, key, encrypted);
            sha256 = dump.get(DatabaseDumpModel.SHA256);
        }
        DurableFiles.restrictToOwner(encrypted);
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(dump.get(DatabaseDumpModel.ENGINE));
        PsqlInputScan scan = engine == null ? null : engine.loadScan();
        DumpSource.Sealed verified = DumpSource.Sealed.verified(encrypted, keys, sha256,
            scan == null ? OutputStream.nullOutputStream() : scan);
        RestoreFailure refused = scan == null ? null : scan.refusal();
        if (refused != null) {
            throw refused;
        }
        return verified;
    }

    /**
     * Removes a dump's artifact from its target, then its row ({@link UploadLedger#delete(Row)}); a dump in a Borg
     * repository through BorgDumps.
     *
     * @throws Violations {@code backup_delete_failed} when the target cannot be reached; the row stays
     */
    public static void delete(@NonNull Row dump) {
        Row storage = BorgDumps.storageOf(dump);
        if (BorgBackups.isBorg(storage)) {
            BorgDumps.delete(dump, Objects.requireNonNull(storage));
            return;
        }
        LEDGER.delete(dump);
    }

    /**
     * Judges every dump whose storage stopped answering before it was read back, and removes what failed ones left on
     * a storage that did not answer then ({@link UploadLedger#lookAgain}, {@link UploadLedger#sweepLeftovers}).
     */
    public static void settleSent() {
        LEDGER.lookAgain(new UploadLedger.Looked() {
            @Override
            public void whole(@NonNull Row dump) {
                Integer databaseId = dump.get(DatabaseDumpModel.DATABASE_ID);
                Row database = databaseId == null ? null : Models.get(DatabaseModel.class).findById(databaseId);
                if (database != null) {
                    RETENTION.sweep(databaseId, database.get(DatabaseModel.DUMPS_KEPT), keepingFiles(),
                        DatabaseBackups::delete);
                }
            }

            @Override
            public void lost(@NonNull Row dump, @NonNull Microcopy why) {
                sendAlert(dump.get(DatabaseDumpModel.DATABASE_NAME), why);
            }
        });
        LEDGER.sweepLeftovers();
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
     * Removes every staging entry a previous process wrote, on the configured staging root and every storage area's.
     *
     * AIDEV-NOTE: an entry this process wrote is skipped ({@link BootSettle}): the sweep runs off the boot thread, so
     * a dump started right after boot may already stage, and no work of an earlier process can still own one. An area
     * given up later is swept then ({@link #areaGivenUp}); areas that cannot be read are named in a warning.
     */
    static void sweepStaging() {
        sweepLeftovers(stagingRoot(), "");
        for (Path area : areaRoots("swept at boot")) {
            sweepLeftovers(areaStagingRoot(area), "");
        }
    }

    /**
     * The boot sweep of an app's backups' and restores' work: every entry under the installation's {@code root} (which
     * moves and Borg's lists share) and under each storage area's work folder ({@link #areaWorkRoot}) that a previous
     * process wrote and {@code abandoned} establishes as that work's, left behind.
     */
    public static void sweepWork(@NonNull Path root, @NonNull Predicate<Path> abandoned) {
        sweepLeftovers(root, abandoned);
        for (Path area : areaRoots("swept at boot")) {
            sweepLeftovers(areaWorkRoot(area), abandoned);
        }
    }

    /**
     * {@link #sweepStaging}'s one sweep over any staging root: every entry under {@code root} whose name starts with
     * {@code prefix} that a previous process wrote is removed (a move between servers sweeps its own this way).
     */
    public static void sweepLeftovers(@NonNull Path root, @NonNull String prefix) {
        sweepLeftovers(root, entry -> entry.getFileName().toString().startsWith(prefix));
    }

    /** {@link #sweepLeftovers(Path, String)} of the entries {@code taken} accepts. */
    private static void sweepLeftovers(@NonNull Path root, @NonNull Predicate<Path> taken) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> entries;
        try (Stream<Path> listed = Files.list(root)) {
            entries = listed.filter(taken).toList();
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

    /** @return the configured staging root dumps are staged under when no storage area of this machine has more room */
    public static @NonNull Path stagingRoot() {
        return backupRoot().resolve(STAGING_SUBDIRECTORY);
    }

    /**
     * One disk a dump may be staged on.
     *
     * @param root      the staging root on it: the configured one, or a storage area's own staging folder
     * @param area      the storage area's mount point, null for the configured root
     * @param freeBytes what the disk has free for this process
     */
    public record StagingDisk(@NonNull Path root, @Nullable Path area, long freeBytes) {
    }

    /**
     * The order a dump tries its staging disks in: the most free space first, the configured root first of equals.
     *
     * @param measured the disks, the configured root first
     */
    public static @NonNull List<StagingDisk> ranked(@NonNull List<StagingDisk> measured) {
        List<StagingDisk> ranked = new ArrayList<>(measured);
        // A stable sort: of two disks with as much room, the one listed first (the configured root) is taken.
        ranked.sort(Comparator.comparingLong(StagingDisk::freeBytes).reversed());
        return List.copyOf(ranked);
    }

    /**
     * The staging disks of this machine as they are now: the configured root's, then each storage area's of this
     * machine on a disk none listed before it is on, measured.
     */
    static @NonNull List<StagingDisk> measuredStagingDisks() throws IOException {
        Path configured = stagingRoot();
        Files.createDirectories(configured);
        FileStore configuredDisk = Files.getFileStore(configured);
        List<StagingDisk> disks = new ArrayList<>();
        disks.add(new StagingDisk(configured, null, configuredDisk.getUsableSpace()));
        Set<FileStore> seen = new HashSet<>(List.of(configuredDisk));
        for (Path area : areaRoots("a candidate for this dump")) {
            try {
                if (!Files.isDirectory(area)) {
                    continue;
                }
                FileStore disk = Files.getFileStore(area);
                if (seen.add(disk)) {
                    disks.add(new StagingDisk(areaStagingRoot(area), area, disk.getUsableSpace()));
                }
            } catch (IOException | RuntimeException unreadable) {
                Blast.log("STAGING: could not measure the storage area", area, ":",
                    unreadable.getMessage());
            }
        }
        return disks;
    }

    /**
     * The mount point of each storage area of this machine, in the areas' order.
     *
     * @param missed what an area left out misses, for the warning when the areas cannot be read
     */
    private static @NonNull List<Path> areaRoots(@NonNull String missed) {
        List<Path> roots = new ArrayList<>();
        try {
            for (StorageAreas.Area area : StorageAreas.of(HostModel.localHostRow())) {
                roots.add(Path.of(area.root()));
            }
        } catch (RuntimeException unreadable) {
            Blast.log("WARNING: STAGING: this machine's storage areas could not be read, so none of their staging"
                + " folders is " + missed + ":", HohenheimViolations.reasonOf(unreadable));
        }
        return roots;
    }

    /** @return the dump staging root on a storage area: its staging folder's {@link #STAGING_SUBDIRECTORY} */
    public static @NonNull Path areaStagingRoot(@NonNull Path area) {
        return area.resolve(PrivilegedHelper.STAGING_FOLDER).resolve(STAGING_SUBDIRECTORY);
    }

    /** @return the work root of an app's backups and restores on a storage area: {@link #WORK_SUBDIRECTORY} there */
    public static @NonNull Path areaWorkRoot(@NonNull Path area) {
        return area.resolve(PrivilegedHelper.STAGING_FOLDER).resolve(WORK_SUBDIRECTORY);
    }

    /**
     * Forgets what was decided of a storage area of this machine given up, and sweeps what earlier processes left in
     * its staging root, which no boot sweep reaches once the area is gone.
     */
    public static void areaGivenUp(@NonNull Path area) {
        AREA_FOLDERS.remove(area);
        sweepLeftovers(areaStagingRoot(area), "");
        sweepLeftovers(areaWorkRoot(area), "");
    }

    /**
     * Whether a storage area's staging folder is this process's own to stage in now, made when missing only where the
     * area's drive is established there or by the helper, which judges the mount (AreaStorages.stagingFooting).
     *
     * AIDEV-NOTE: nothing is ever made beneath the empty mount point of a drive that is away: a decision is reused
     * only while the area stays established, so a drive taken away after it is judged again. An area away or closed is
     * asked again at the next use (one helper call each while its drive is away), never remembered as passed over.
     */
    public static boolean ownsAreaStaging(@NonNull Path area) {
        AreaStorages.StagingFooting footing;
        try {
            footing = AreaStorages.stagingFooting(area);
        } catch (RuntimeException unreadable) {
            Blast.log("STAGING: whether the storage area", area, "is there could not be read; staging elsewhere:",
                HohenheimViolations.reasonOf(unreadable));
            return false;
        }
        boolean established = footing == AreaStorages.StagingFooting.ESTABLISHED;
        Boolean decided = AREA_FOLDERS.get(area);
        if (decided != null && established) {
            return decided;
        }
        AREA_FOLDERS.remove(area);
        boolean owned = ownStagingFolder(area, footing);
        if (owned || established) {
            AREA_FOLDERS.put(area, owned);
        }
        return owned;
    }

    /**
     * Whether each storage area's staging folder is this process's own, decided once per area while it stays
     * established: a sudo call per dump would ask the same question every time.
     *
     * AIDEV-NOTE: forgotten when the area is given up ({@link #areaGivenUp}), its staging fails or it is no longer
     * established; an area found not this process's own (an older helper) stays passed over until then or a restart,
     * which a helper install brings.
     */
    private static final Map<Path, Boolean> AREA_FOLDERS = new ConcurrentHashMap<>();

    /** Creates a fresh owner-only directory under the staging root of the disk with the most free space. */
    public static @NonNull Path stagingDirectory(@NonNull String prefix) throws IOException {
        return stagingDirectoryOn(ranked(measuredStagingDisks()), prefix);
    }

    /**
     * {@link #stagingDirectory} on the disks given, in their order: the first whose staging root this process may
     * stage in ({@link #ownsAreaStaging} for an area's), else the configured root.
     */
    public static @NonNull Path stagingDirectoryOn(@NonNull List<StagingDisk> ranked, @NonNull String prefix)
            throws IOException {
        for (StagingDisk disk : ranked) {
            Path area = disk.area();
            if (area == null) {
                return stagingDirectoryIn(disk.root(), prefix);
            }
            if (ownsAreaStaging(area)) {
                try {
                    return stagingDirectoryIn(disk.root(), prefix);
                } catch (IOException | RuntimeException failed) {
                    AREA_FOLDERS.remove(area);
                    Blast.log("STAGING: could not stage on the storage area", area, "; staging elsewhere:",
                        HohenheimViolations.reasonOf(failed));
                }
            }
        }
        return stagingDirectoryIn(stagingRoot(), prefix);
    }

    /**
     * {@link #stagingDirectory} on one staging root, both owner-only.
     *
     * @throws DomainRefusal {@code database_staging_unsafe} naming the directory and why when it is not a directory of
     *                       its own or cannot be narrowed to its owner; nothing is staged in it
     */
    private static @NonNull Path stagingDirectoryIn(@NonNull Path root, @NonNull String prefix) throws IOException {
        Files.createDirectories(root);
        restrictToOwner(root);
        return ownerOnlyDirectory(root, prefix);
    }

    /**
     * Makes a storage area's staging folder this process's own, owner-only: made here where the area's drive is
     * established there and the process may, else by the privileged helper ({@code staging-own}), which gives it to
     * the caller sudo names; for an area not established, only a helper that judges the mount (since 59) is asked.
     *
     * @return whether it is this process's own now; why not is logged
     */
    private static boolean ownStagingFolder(@NonNull Path area, AreaStorages.@NonNull StagingFooting footing) {
        Path folder = area.resolve(PrivilegedHelper.STAGING_FOLDER);
        if (footing == AreaStorages.StagingFooting.CLOSED) {
            Blast.log("STAGING: the storage area", area, "is the place of a pool that is not open; staging elsewhere");
            return false;
        }
        if (footing == AreaStorages.StagingFooting.ESTABLISHED) {
            try {
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(folder);
                }
                if (DurableFiles.restrictDirectoryToOwner(folder) && Files.isWritable(folder)) {
                    return true;
                }
            } catch (IOException | UncheckedIOException | SecurityException notOwn) {
                // Root's area, or a folder another account made: the helper gives it to this process.
            }
        }
        HostShell local = HostShell.local();
        int since = footing == AreaStorages.StagingFooting.ESTABLISHED ? PrivilegedHelper.Verb.STAGING_OWN.since()
            : PrivilegedHelper.MOUNT_JUDGED_STAGING;
        HostShell.Result given = local.run(PrivilegedHelper.throughHelper(local, since,
            PrivilegedHelper.Verb.STAGING_OWN, area.toString()));
        try {
            if (given.ok() && DurableFiles.restrictDirectoryToOwner(folder) && Files.isWritable(folder)) {
                return true;
            }
        } catch (UncheckedIOException | SecurityException notOwn) {
            // Said below.
        }
        Blast.log("STAGING: the staging folder", folder, "of the storage area", area, "is not this process's own"
            + (footing == AreaStorages.StagingFooting.ESTABLISHED ? "" : " (its drive not established there)")
            + "; staging elsewhere:", given.text().trim());
        return false;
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
                .withArg("path", directory.toString()).withArg("reason", why)).asFinalReport();
    }
}
