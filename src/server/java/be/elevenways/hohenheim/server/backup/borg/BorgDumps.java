package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.KeepRule;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Database dumps and this Hohenheim's own recovery archive in a Borg repository (design BG0 module 5): each one file,
 * sent as an archive of its own, found again with its size before it counts, kept by the storage's keep rule per
 * database, read back whole for a restore, and settled when a stopped Hohenheim left one sending.
 *
 * AIDEV-NOTE: what must not go wrong, each a rule here. A dump is COMPLETE only once a list read whole names its
 * archive and Borg's own info of it holds one file of exactly the dump's size ({@link #readBack}); an archive of its
 * name with another size is deleted and the dump FAILED. Borg reads the dump through {@code hohenheim-exact SIZE}
 * ({@link BorgHelper#EXACT}), which fails a short input, so an input cut off never becomes an archive. Only
 * {@link #keep} and a person's {@link #delete} remove archives, each naming them: the keep rule's of this database's
 * own complete rows of this controller, never a found one and never the newest, and nothing on an append-only storage;
 * a removed database is never dumped again, so its archives stay. No secret reaches an argument, a label, a row or a
 * log: the dump goes in on standard input, the database's password never reaches the helper, and Borg's words are
 * masked by the storage's secrets ({@link BorgBackups#literal}).
 *
 * AIDEV-NOTE: the recovery archive holds the database that holds the repository's passphrase, so it goes to a
 * repository only once that passphrase was shown to a person ({@link #recoveryRefusal}); until then a lost server
 * takes both.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgDumps {

    /** The archive's comment, which says what it holds to a Hohenheim that finds it without a row. */
    static final String KIND = "kind";
    static final String KIND_DUMP = "database_dump";
    static final String KIND_RECOVERY = "recovery_archive";
    static final String SIZE = "size";
    static final String SHA256 = "sha256";
    static final String FILE = "file";
    static final String DATABASE = "database";
    static final String ENGINE = "engine";
    static final String DB_NAME = "db_name";
    static final String IMAGE = "image";

    /** The longest text a comment of an archive this Hohenheim did not make is read with. */
    private static final int COMMENT_LIMIT = 4096;

    /** A recovery archive's name: the controller's token and its start in UTC. */
    static final Pattern RECOVERY_NAME = Pattern.compile("hohenheim-([a-z0-9]+)-recovery-([0-9]{8}T[0-9]{6}Z)");

    /** Borg's checkpoint interval, in seconds, for one file sent: a year, so none is written (see {@link #store}). */
    private static final String NO_CHECKPOINTS = "31536000";

    /**
     * Borg's chunker for a database dump: chunks of 16 KiB to 256 KiB, 64 KiB (2^16) as Borg's mask aims and about
     * 80 KiB measured, where Borg's default ({@code buzhash,19,23,21,4095}) makes 512 KiB to 8 MiB, 2 MiB as it aims.
     *
     * AIDEV-NOTE: ruled 2026-12-17 from a measurement on PostgreSQL: an UPDATE that moves a row to the table's end
     * changes the dump in two places, and with the default chunker each costs a whole chunk: 2.6 to 6.7 MB added per
     * 16 MB of dump, against 19 to 44 KB with these, at about 200 chunks per 16 MB. Apps keep Borg's default (their
     * files change whole) and so does the recovery archive (sealed, never alike twice). Memory, by Borg's own formula
     * (internals, "Indexes / Caches memory usage"): the client's chunks index costs 44 bytes per chunk the REPOSITORY
     * holds (the repository index, 40 per chunk, lives on the repository's server), a hash table allocating up to
     * {@code / 0.25 load * (1 + 2 growth)}, so 528 bytes per chunk at worst; a stream read from standard input has no
     * files cache. A 50 GB dump is about 600,000 chunks: at most 320 MB, beside Borg's own 75 to 125 MB (measured),
     * well inside the helper's 1 GB. It ends at about 1.8 million distinct chunks in the repository at the worst
     * allocation (7.6 million at the usual 0.75 load and 1.1 growth), apps' 2 MiB chunks counted alike: some 150 GB,
     * or 640 GB, of distinct dump data at this chunk size; beyond that {@code backup.borg_memory_mb} is raised, and a
     * kill for memory says so.
     */
    public static final String DUMP_CHUNKER = "buzhash,14,18,16,4095";

    /** The dump rows this process makes now, from their row to their end: never settled beside them. */
    private static final Set<Integer> MAKING = ConcurrentHashMap.newKeySet();

    private BorgDumps() {
    }

    /** What is sent: the file's bytes from the first, exactly as many as said. */
    @FunctionalInterface
    public interface Source {
        @NonNull InputStream open() throws IOException;
    }

    /**
     * One file as the repository keeps it, found again.
     *
     * @param addedBytes what it added to the repository, null when Borg did not say
     */
    public record Stored(@NonNull String archive, @NonNull String archiveId, long size, @Nullable Long addedBytes) {
    }

    /** A sending whose end is not known: the repository could not be read after Borg ended. Neither made nor failed. */
    public static final class Unknown extends IOException {

        private final transient Microcopy words;

        Unknown(@NonNull Microcopy words) {
            super(HohenheimViolations.textOf(words));
            this.words = words;
        }

        public @NonNull Microcopy words() {
            return this.words;
        }
    }

    // -- a database's dump -----------------------------------------------------------------------------------------

    /** Marks a dump row as made by this process until {@link #made}: no settle touches it meanwhile. */
    public static void making(int dumpId) {
        MAKING.add(dumpId);
    }

    /** The dump row's making ended, whatever came of it. */
    public static void made(int dumpId) {
        MAKING.remove(dumpId);
    }

    /**
     * Sends one verified dump as its own archive, finds it again, then keeps what the storage keeps of its database:
     * all in the repository's turn, after the rows an earlier process left sending to it were settled.
     *
     * @param file   the name the dump has in the archive
     * @param size   the dump's plain bytes, exactly what {@code source} gives
     * @param sha256 the plain dump's checksum, which a restore compares
     * @return the dump's row, COMPLETE
     * @throws BackupStorages.Failure in words when it is not in the repository whole
     * @throws Unknown                when the repository could not be read after Borg ended; the row stays sending
     */
    public static @NonNull Row send(BorgBackups.@NonNull Repository repository, @NonNull Row dump,
                                    @NonNull String file, long size, @NonNull String sha256,
                                    @NonNull Source source) throws IOException {
        int id = dump.get(DatabaseDumpModel.ID);
        Integer databaseId = dump.get(DatabaseDumpModel.DATABASE_ID);
        String archive = "hohenheim-" + ControllerIdentity.token() + "-" + codeOf(databaseId) + "-"
            + UtcStamp.archive(Objects.requireNonNullElseGet(dump.get(DatabaseDumpModel.CREATED_AT), Now::instant))
            + "-" + id;
        Row server = Models.get(HostModel.class).findByName(repository.serverName());
        String helper = BorgHelper.dumpHandle(server == null ? 0 : server.get(HostModel.ID), id);
        Map<String, Object> journal = new LinkedHashMap<>();
        journal.put(BorgBackups.SERVER, repository.serverName());
        journal.put(BorgBackups.HELPER, helper);
        dump.set(DatabaseDumpModel.REMOTE_KEY, archive);
        dump.set(DatabaseDumpModel.SHA256, sha256);
        dump.set(DatabaseDumpModel.SIZE_BYTES, size);
        dump.set(DatabaseDumpModel.SUMMARY, new LinkedHashMap<>(Map.of(InstanceBackupModel.SUMMARY_RUN, journal)));
        Models.get(DatabaseDumpModel.class).saveWritten(dump);
        Map<String, Object> comment = new LinkedHashMap<>();
        comment.put(KIND, KIND_DUMP);
        comment.put(DATABASE, String.valueOf((Object) dump.get(DatabaseDumpModel.DATABASE_NAME)));
        comment.put(ENGINE, String.valueOf((Object) dump.get(DatabaseDumpModel.ENGINE)));
        comment.put(DB_NAME, String.valueOf((Object) dump.get(DatabaseDumpModel.DB_NAME)));
        comment.put(IMAGE, String.valueOf((Object) dump.get(DatabaseDumpModel.IMAGE)));
        comment.put(FILE, file);
        comment.put(SIZE, size);
        comment.put(SHA256, sha256);
        return BorgRuns.writing(repository.address(), () -> {
            settleStuck(repository);
            Stored stored = store(repository, archive, file, comment, size, source, helper, DUMP_CHUNKER);
            complete(dump, stored);
            if (databaseId != null) {
                try {
                    keep(repository, databaseId, String.valueOf((Object) dump.get(
                        DatabaseDumpModel.DATABASE_NAME)));
                } catch (RuntimeException unkept) {
                    // The dump is made; what the keep rule could not do is left for the next dump.
                    Blast.log("BORG: the keep rule of database", databaseId, "did not run -", unkept.getMessage());
                }
            }
            return Objects.requireNonNull(Models.get(DatabaseDumpModel.class).findById(id), "its row is ours");
        });
    }

    /** Writes a dump's row COMPLETE with what Borg gave, its journal taken out. */
    private static void complete(@NonNull Row dump, @NonNull Stored stored) {
        Map<String, Object> summary = new LinkedHashMap<>(RawValues.map(dump.get(DatabaseDumpModel.SUMMARY)));
        summary.remove(InstanceBackupModel.SUMMARY_RUN);
        summary.put(InstanceBackupModel.SUMMARY_ARCHIVE_ID, stored.archiveId());
        if (stored.addedBytes() != null) {
            summary.put(InstanceBackupModel.SUMMARY_ADDED_BYTES, stored.addedBytes());
        }
        dump.set(DatabaseDumpModel.SUMMARY, summary);
        dump.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
        dump.set(DatabaseDumpModel.ERROR, null);
        Models.get(DatabaseDumpModel.class).saveWrittenUnlessGone(dump);
    }

    /** Fails a dump's row in the words it failed with, its journal taken out. */
    public static void fail(@NonNull Row dump, @NonNull String error) {
        Map<String, Object> summary = new LinkedHashMap<>(RawValues.map(dump.get(DatabaseDumpModel.SUMMARY)));
        summary.remove(InstanceBackupModel.SUMMARY_RUN);
        dump.set(DatabaseDumpModel.SUMMARY, summary);
        dump.set(DatabaseDumpModel.STATUS, BackupStatus.FAILED.key());
        dump.set(DatabaseDumpModel.ERROR, error);
        Models.get(DatabaseDumpModel.class).saveWrittenUnlessGone(dump);
    }

    /** @return the database's code as its archives carry it, its letters then its number */
    private static @NonNull String codeOf(@Nullable Integer databaseId) {
        String key = String.valueOf(databaseId);
        return Objects.requireNonNullElse(databaseId == null ? null
            : RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, key), DatabaseModel.CODE.prefix() + key);
    }

    /**
     * Settles, in the repository's turn, every dump row to this storage that sends nothing now: its helper's end
     * awaited, then its archive looked for; there whole = COMPLETE, there with another size = deleted and FAILED,
     * not there = FAILED, the repository unread = left as it is.
     */
    static void settleStuck(BorgBackups.@NonNull Repository repository) {
        for (Row row : Models.get(DatabaseDumpModel.class).find().noCache()
                .where(DatabaseDumpModel.TARGET_ID.eq(repository.storageId()))
                .where(DatabaseDumpModel.STATUS.eq(BackupStatus.UPLOADING.key())).all()) {
            if (!MAKING.contains((Integer) row.get(DatabaseDumpModel.ID))) {
                settle(repository, row);
            }
        }
    }

    private static void settle(BorgBackups.@NonNull Repository repository, @NonNull Row row) {
        Map<String, Object> journal = RawValues.map(RawValues.map(row.get(DatabaseDumpModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_RUN));
        if (journal.get(BorgBackups.SERVER) instanceof String server
                && journal.get(BorgBackups.HELPER) instanceof String helper) {
            Boolean running = BorgHelper.running(server, helper);
            if (running == null || running) {
                // Still sending, or not known whether it is: settled at a later turn.
                return;
            }
            BorgHelper.removeHelper(server, helper);
        }
        String archive = row.get(DatabaseDumpModel.REMOTE_KEY);
        Long size = row.get(DatabaseDumpModel.SIZE_BYTES);
        if (archive == null || size == null) {
            fail(row, StoredRefusalWords.line(words("borg_dump_never_sent")));
            return;
        }
        try {
            complete(row, readBack(repository, archive, size, null, null, true));
        } catch (BackupStorages.Failure failed) {
            fail(row, StoredRefusalWords.line(failed.words()));
        } catch (IOException unknown) {
            // Neither there nor known to be absent: left sending, settled at a later turn.
            Blast.log("BORG: dump", row.get(DatabaseDumpModel.ID), "left as it is -", unknown.getMessage());
        }
    }

    // -- one file into the repository and back ---------------------------------------------------------------------

    /**
     * Sends one file as its own archive through {@code hohenheim-exact} and finds it again whole: the caller holds
     * the repository's turn.
     *
     * @param handle  the helper's name, null for a new one
     * @param chunker Borg's {@code --chunker-params}, null for its default
     * @throws BackupStorages.Failure in words when it is not in the repository whole
     * @throws Unknown                when the repository could not be read after Borg ended
     */
    static @NonNull Stored store(BorgBackups.@NonNull Repository repository, @NonNull String archive,
                                 @NonNull String file, @NonNull Map<String, Object> comment, long size,
                                 @NonNull Source source, @Nullable String handle, @Nullable String chunker)
            throws IOException {
        // No checkpoints: a dump that did not reach the repository whole is sent again whole by the next run, and a
        // checkpoint of a part of one could never be restored, only cost room no keep rule names.
        // AIDEV-NOTE: Borg reads {..} in a comment as its own placeholder (measured: "Invalid placeholder", exit 6),
        // so every brace of the JSON is doubled; Borg's info gives the comment back single.
        List<String> arguments = new ArrayList<>(List.of("create", "--json", "--compression", "zstd,3",
            "--checkpoint-interval", NO_CHECKPOINTS, "--lock-wait", BorgBackups.LOCK_WAIT));
        if (chunker != null) {
            arguments.addAll(List.of("--chunker-params", chunker));
        }
        arguments.addAll(List.of("--comment", new Dry().stringifyJsonTree(comment).replace("{", "{{")
            .replace("}", "}}"), "--stdin-name", file, "--content-from-command",
            BorgHelper.ARCHIVE_PREFIX + archive, "--", BorgHelper.EXACT, String.valueOf(size)));
        BorgHelper.Outcome sent;
        try (InputStream in = source.open()) {
            sent = BorgHelper.feed(repository.serverName(), repository.address(), repository.pinned(),
                repository.secrets(), arguments, in, handle);
        } catch (IOException notFed) {
            // Borg was not handed all of it: hohenheim-exact ended it, so no archive holds a part. A stream that
            // failed only after its last byte may still have been kept whole before the helper ended: looked for.
            try {
                return readBack(repository, archive, size, null, null, true);
            } catch (BackupStorages.Failure notThere) {
                throw new BackupStorages.Failure(words("borg_dump_not_sent")
                    .withArg("reason", BorgBackups.literal(repository, notFed.getMessage())));
            }
        }
        int exit = sent.exitCode();
        if (exit != 0 && exit != 1 && (exit < 100 || exit > 127)) {
            throw new BackupStorages.Failure(BorgBackups.failureWords(sent));
        }
        Map<String, Object> made = RawValues.map(RawValues.map(BorgBackups.parse(sent.output())).get("archive"));
        Object added = RawValues.map(made.get("stats")).get("deduplicated_size");
        return readBack(repository, archive, size, made.get("id") instanceof String id ? id : null,
            added instanceof Number number ? number.longValue() : null, false);
    }

    /**
     * Finds one archive again: a whole list must name it (with the id Borg gave it, when known), and Borg's own info
     * of it must hold exactly one file of {@code size} bytes; an archive of the name with anything else is deleted.
     *
     * @throws BackupStorages.Failure in words when it is not there whole
     * @throws Unknown                when the repository could not be read
     */
    static @NonNull Stored readBack(BorgBackups.@NonNull Repository repository, @NonNull String archive, long size,
                                    @Nullable String madeId, @Nullable Long added, boolean interrupted)
            throws IOException {
        BorgBackups.Listing listing;
        Info info;
        try {
            listing = BorgBackups.listWhole(repository);
            BorgBackups.Listing.Archive found = listing.archives().get(archive);
            if (found == null || madeId != null && !madeId.equals(found.id())) {
                throw new BackupStorages.Failure(words(interrupted ? "borg_backup_interrupted_gone"
                    : "borg_backup_not_found"));
            }
            info = info(repository, archive);
        } catch (BackupStorages.Failure notThere) {
            throw notThere;
        } catch (IOException unread) {
            throw new Unknown(words("borg_backup_unfound_yet")
                .withArg("reason", BorgBackups.literal(repository, unread.getMessage())));
        }
        if (info.files() != 1 || info.size() != size) {
            Microcopy left = repository.appendOnly() ? words("borg_dump_size_left")
                : BorgBackups.removeArchives(repository, List.of(archive));
            throw new BackupStorages.Failure(words("borg_dump_size_differs").withArg("found", info.size())
                .withArg("size", size).withArg("left", left == null ? words("borg_dump_size_removed") : left));
        }
        return new Stored(archive, info.id(), size, added);
    }

    /**
     * Borg's own account of one archive.
     *
     * @param size    the bytes of its files as Borg read them
     * @param files   how many files it holds
     * @param comment its comment read as an object, empty when it is none
     */
    record Info(@NonNull String id, long size, long files, @NonNull Map<String, Object> comment,
                @Nullable Instant start) {
    }

    /** @throws IOException when Borg did not answer whole */
    static @NonNull Info info(BorgBackups.@NonNull Repository repository, @NonNull String archive)
            throws IOException {
        BorgHelper.Outcome read = BorgRuns.reading(repository.address(), () -> BorgHelper.run(
            repository.serverName(), repository.address(), repository.pinned(), repository.secrets(),
            List.of("info", "--json", "--lock-wait", BorgBackups.LOCK_WAIT, BorgHelper.ARCHIVE_PREFIX + archive),
            BorgBackups.COMMAND_WAIT));
        if (read.exitCode() != 0) {
            throw new IOException("borg info exited " + read.exitCode() + ": "
                + BorgHelper.lastLine(BorgBackups.messagesOf(read.errors())));
        }
        List<?> archives = RawValues.list(RawValues.map(BorgBackups.parse(read.output())).get("archives"));
        if (archives.size() != 1) {
            throw new IOException("borg info named " + archives.size() + " archives");
        }
        Map<String, Object> one = RawValues.map(archives.getFirst());
        Map<String, Object> stats = RawValues.map(one.get("stats"));
        if (!(one.get("id") instanceof String id) || !(stats.get("original_size") instanceof Number size)
                || !(stats.get("nfiles") instanceof Number files)) {
            throw new IOException("borg info answered no size of " + archive);
        }
        Map<String, Object> comment = Map.of();
        if (one.get("comment") instanceof String text && !text.isBlank()) {
            try {
                comment = RawValues.map(new Dry().parse(text, COMMENT_LIMIT));
            } catch (RuntimeException notOurs) {
                comment = Map.of();
            }
        }
        return new Info(id, size.longValue(), files.longValue(), comment, BorgBackups.instantOf(one.get("start")));
    }

    /**
     * Reads one archive's file back into {@code out}, counted and hashed as it streams, in the repository's reading
     * turn: nothing is handed on as good unless every byte and the checksum are the recorded ones.
     *
     * @throws BackupStorages.Failure in words when Borg failed or what came differs in size or checksum; {@code out}
     *                                then holds a part the caller discards
     */
    static void fetch(BorgBackups.@NonNull Repository repository, @NonNull String archive, long size,
                      @Nullable String sha256, @NonNull OutputStream out) throws IOException {
        MessageDigest digest = SecureTokens.sha256();
        long[] counted = {0};
        OutputStream counting = new FilterOutputStream(out) {
            @Override
            public void write(int value) throws IOException {
                digest.update((byte) value);
                counted[0]++;
                this.out.write(value);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                digest.update(bytes, offset, length);
                counted[0] += length;
                this.out.write(bytes, offset, length);
            }
        };
        BorgHelper.Outcome read;
        try {
            read = BorgRuns.reading(repository.address(), () -> BorgHelper.drain(repository.serverName(),
                repository.address(), repository.pinned(), repository.secrets(), List.of("extract", "--stdout",
                    "--lock-wait", BorgBackups.LOCK_WAIT, BorgHelper.ARCHIVE_PREFIX + archive), counting, size));
        } catch (IOException unread) {
            throw new BackupStorages.Failure(words("borg_dump_unread")
                .withArg("reason", BorgBackups.literal(repository, unread.getMessage())));
        }
        if (read.exitCode() != 0) {
            throw new BackupStorages.Failure(BorgBackups.failureWords(read));
        }
        String found = SecureTokens.hex(digest.digest());
        if (counted[0] != size || sha256 != null && !sha256.equals(found)) {
            throw new BackupStorages.Failure(words("borg_dump_read_back_differs").withArg("found", counted[0])
                .withArg("size", size));
        }
    }

    /**
     * Reads a complete dump's file back out of its repository into {@code out}: what a restore stages.
     *
     * @throws BackupStorages.Failure in words when it cannot be read whole as recorded
     */
    public static void fetch(@NonNull Row dump, @NonNull Row storage, @NonNull OutputStream out) throws IOException {
        String archive = dump.get(DatabaseDumpModel.REMOTE_KEY);
        Long size = dump.get(DatabaseDumpModel.SIZE_BYTES);
        if (!DatabaseDumpModel.isRestorable(dump) || archive == null || size == null) {
            throw new IOException("Dump " + dump.get(DatabaseDumpModel.ID) + " is not complete");
        }
        BorgBackups.Repository repository;
        try {
            repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        } catch (Violations unusable) {
            throw new BackupStorages.Failure(unusable.all().getFirst().message());
        }
        fetch(repository, archive, size, dump.get(DatabaseDumpModel.SHA256), out);
    }

    // -- the keep rule ---------------------------------------------------------------------------------------------

    /**
     * Removes what the storage no longer keeps of one database: the archives the keep rule names of its own complete
     * rows of this controller, then gives the room back. A failure is logged and left for the next dump.
     */
    private static void keep(BorgBackups.@NonNull Repository repository, int databaseId, @NonNull String name) {
        if (repository.appendOnly()) {
            return;
        }
        Map<Integer, Row> byId = new LinkedHashMap<>();
        List<KeepRule.Made<Integer>> made = new ArrayList<>();
        for (Row row : ownComplete(repository.storageId(), databaseId)) {
            byId.put(row.get(DatabaseDumpModel.ID), row);
            made.add(new KeepRule.Made<>(row.get(DatabaseDumpModel.ID), madeAt(row)));
        }
        List<Integer> removed = KeepRule.removed(made, repository.keep(), OfficeZone.office());
        if (removed.isEmpty()) {
            return;
        }
        List<String> names = new ArrayList<>();
        for (Integer id : removed) {
            names.add(byId.get(id).get(DatabaseDumpModel.REMOTE_KEY));
        }
        Microcopy failed = BorgBackups.removeArchives(repository, names);
        if (failed != null) {
            Blast.log("BORG: the keep rule of database", name, "removed nothing -", failed.key());
            return;
        }
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.in(removed)).delete();
        Microcopy notCompacted = BorgBackups.compact(repository);
        Blast.log("BORG: the keep rule of database", name, "removed", names, notCompacted == null ? ""
            : "- the room was not given back: " + notCompacted.key());
    }

    /**
     * @return what the next dump of a database removes from its storage by the keep rule, its rows oldest first; none
     *         for an append-only storage or one that keeps everything
     */
    public static @NonNull List<Row> removedByNext(@NonNull Row storage, int databaseId, @NonNull Instant next) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        if (repository.appendOnly()) {
            return List.of();
        }
        Map<Integer, Row> byId = new LinkedHashMap<>();
        List<KeepRule.Made<Integer>> made = new ArrayList<>();
        for (Row row : ownComplete(repository.storageId(), databaseId)) {
            byId.put(row.get(DatabaseDumpModel.ID), row);
            made.add(new KeepRule.Made<>(row.get(DatabaseDumpModel.ID), madeAt(row)));
        }
        List<Row> removed = new ArrayList<>();
        for (Integer id : KeepRule.removedAfterNext(made, next, repository.keep(), OfficeZone.office())) {
            removed.add(byId.get(id));
        }
        return removed;
    }

    /** THE rows the keep rule sees ({@link BorgLedger#ownComplete}). */
    private static @NonNull List<Row> ownComplete(int storageId, int databaseId) {
        return BorgLedger.DUMPS.ownComplete(storageId, databaseId);
    }

    private static @NonNull Instant madeAt(@NonNull Row row) {
        return Objects.requireNonNullElse(row.get(DatabaseDumpModel.CREATED_AT), Instant.EPOCH);
    }

    // -- one dump removed by a person ------------------------------------------------------------------------------

    /**
     * Removes one dump from its repository, then its row ({@link BorgLedger#delete}).
     *
     * @throws Violations when it is being sent, the storage takes new backups only, or the repository refused
     */
    public static void delete(@NonNull Row dump, @NonNull Row storage) {
        BorgLedger.DUMPS.delete(dump, () -> BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME),
            MAKING.contains((Integer) dump.get(DatabaseDumpModel.ID)));
    }

    // -- a whole read of the repository ----------------------------------------------------------------------------

    /**
     * Makes the row of a database's archive found without one, from Borg's own account and its comment: only an
     * archive holding one file of the size its comment says is taken in (BorgLedger#reconcile).
     */
    static void found(BorgBackups.@NonNull Repository repository, BorgBackups.Listing.@NonNull Archive archive,
                      @NonNull Matcher name) {
        Info info;
        try {
            info = info(repository, archive.name());
        } catch (IOException | RuntimeException unread) {
            Blast.log("BORG: could not read found dump", archive.name(), "-", unread.getMessage());
            return;
        }
        Map<String, Object> comment = info.comment();
        String engine = comment.get(ENGINE) instanceof String text ? text : null;
        if (!KIND_DUMP.equals(comment.get(KIND)) || !(comment.get(SIZE) instanceof Number size)
                || size.longValue() != info.size() || info.files() != 1 || engine == null
                || ManagedDatabase.Engine.forToken(engine) == null
                || !(comment.get(SHA256) instanceof String sha256) || !sha256.matches("[0-9a-f]{64}")) {
            // Not one whole dump as Hohenheim writes it: never a row a restore could read.
            Blast.log("BORG: found archive", archive.name(), "is no whole dump; left without a row");
            return;
        }
        Row row = Models.get(DatabaseDumpModel.class).createEmptyRow();
        // Its database is this installation's only when this controller made it and the code still names one here.
        if (ControllerIdentity.token().equals(name.group(1))) {
            String key = RecordCodes.keyOfCode(DatabaseModel.MODEL_ID, name.group(2));
            if (key != null && Models.get(DatabaseModel.class).findById(Integer.valueOf(key)) != null) {
                row.set(DatabaseDumpModel.DATABASE_ID, Integer.valueOf(key));
            }
        }
        row.set(DatabaseDumpModel.DATABASE_NAME, textOf(comment.get(DATABASE)));
        row.set(DatabaseDumpModel.ENGINE, engine);
        row.set(DatabaseDumpModel.DB_NAME, textOf(comment.get(DB_NAME)));
        row.set(DatabaseDumpModel.IMAGE, textOf(comment.get(IMAGE)));
        row.set(DatabaseDumpModel.TARGET_ID, repository.storageId());
        row.set(DatabaseDumpModel.STATUS, BackupStatus.COMPLETE.key());
        row.set(DatabaseDumpModel.REMOTE_KEY, archive.name());
        row.set(DatabaseDumpModel.SIZE_BYTES, info.size());
        row.set(DatabaseDumpModel.SHA256, sha256);
        row.set(DatabaseDumpModel.SUMMARY, new LinkedHashMap<>(Map.of(InstanceBackupModel.SUMMARY_FOUND, true,
            InstanceBackupModel.SUMMARY_ARCHIVE_ID, archive.id())));
        if (archive.start() != null) {
            row.set(DatabaseDumpModel.CREATED_AT, archive.start());
        }
        Models.get(DatabaseDumpModel.class).save(row);
    }

    private static @Nullable String textOf(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    // -- the recovery archive --------------------------------------------------------------------------------------

    /**
     * @return why this storage takes no recovery archive now: its passphrase, inside that archive, was never shown
     *         to a person (FO144 6); null for a storage that is no Borg repository or whose passphrase was shown
     */
    public static @Nullable Microcopy recoveryRefusal(@NonNull Row storage) {
        return BorgBackups.isBorg(storage) && BorgSheet.neverShown(storage) ? words("borg_recovery_never_shown")
            : null;
    }

    /**
     * Sends a recovery archive as its own archive and finds it again, then keeps what the storage keeps of this
     * controller's recovery archives: in the repository's turn.
     *
     * @return the archive's name
     * @throws Violations             the {@link #recoveryRefusal} while the passphrase was never shown
     * @throws BackupStorages.Failure in words when it is not in the repository whole
     */
    public static @NonNull Stored sendRecovery(@NonNull Row storage, @NonNull Path file) throws IOException {
        Microcopy refused = recoveryRefusal(storage);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        long size = Files.size(file);
        String sha256 = SecureTokens.sha256Hex(file);
        String archive = "hohenheim-" + ControllerIdentity.token() + "-recovery-" + UtcStamp.archive(Now.instant());
        Map<String, Object> comment = new LinkedHashMap<>();
        comment.put(KIND, KIND_RECOVERY);
        comment.put(FILE, file.getFileName().toString());
        comment.put(SIZE, size);
        comment.put(SHA256, sha256);
        return BorgRuns.writing(repository.address(), () -> {
            Stored stored = store(repository, archive, file.getFileName().toString(), comment, size,
                () -> Files.newInputStream(file), null, null);
            keepRecovery(repository);
            return stored;
        });
    }

    /** @return the recovery archives the storage's repository holds, any Hohenheim's, newest first */
    public static @NonNull List<String> recoveryArchives(@NonNull Row storage) throws IOException {
        BorgBackups.Listing listing = BorgBackups.listWhole(BorgBackups.repositoryOf(storage,
            HostModel.LOCAL_HOST_NAME));
        List<BorgBackups.Listing.Archive> recovery = new ArrayList<>();
        for (BorgBackups.Listing.Archive archive : listing.archives().values()) {
            if (RECOVERY_NAME.matcher(archive.name()).matches()) {
                recovery.add(archive);
            }
        }
        recovery.sort(Comparator.comparing(BorgBackups.Listing.Archive::name).reversed());
        return recovery.stream().map(BorgBackups.Listing.Archive::name).toList();
    }

    /**
     * Reads one recovery archive back into {@code into}, its size and checksum compared with what its comment
     * recorded before it is handed on.
     *
     * @throws BackupStorages.Failure in words when it is no recovery archive or does not read back whole; nothing is
     *                                left at {@code into} then
     */
    public static void fetchRecovery(@NonNull Row storage, @NonNull String archive, @NonNull Path into)
            throws IOException {
        if (!RECOVERY_NAME.matcher(archive).matches()) {
            throw new BackupStorages.Failure(words("borg_recovery_not_one").withArg("name", archive));
        }
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        Info info = info(repository, archive);
        if (!KIND_RECOVERY.equals(info.comment().get(KIND)) || info.files() != 1
                || !(info.comment().get(SIZE) instanceof Number size) || size.longValue() != info.size()) {
            throw new BackupStorages.Failure(words("borg_recovery_not_one").withArg("name", archive));
        }
        boolean whole = false;
        try (OutputStream out = Files.newOutputStream(into)) {
            fetch(repository, archive, info.size(), textOf(info.comment().get(SHA256)), out);
            whole = true;
        } finally {
            if (!whole) {
                Files.deleteIfExists(into);
            }
        }
    }

    /** Removes the recovery archives of this controller the storage's keep rule no longer keeps. */
    private static void keepRecovery(BorgBackups.@NonNull Repository repository) throws IOException {
        if (repository.appendOnly()) {
            return;
        }
        BorgBackups.Listing listing = BorgBackups.listWhole(repository);
        List<KeepRule.Made<String>> made = new ArrayList<>();
        for (BorgBackups.Listing.Archive archive : listing.archives().values()) {
            Matcher recovery = RECOVERY_NAME.matcher(archive.name());
            if (recovery.matches() && ControllerIdentity.token().equals(recovery.group(1)) && archive.start() != null) {
                made.add(new KeepRule.Made<>(archive.name(), archive.start()));
            }
        }
        List<String> removed = KeepRule.removed(made, repository.keep(), OfficeZone.office());
        if (removed.isEmpty()) {
            return;
        }
        Microcopy failed = BorgBackups.removeArchives(repository, removed);
        Microcopy notCompacted = failed == null ? BorgBackups.compact(repository) : null;
        Blast.log("BORG: recovery archives the keep rule named", removed, failed == null ? "removed"
            : "left - " + failed.key(), notCompacted == null ? "" : "- room not given back: " + notCompacted.key());
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }

    /** @return the storage row a dump was sent to, null when it is gone */
    public static @Nullable Row storageOf(@NonNull Row dump) {
        Integer id = dump.get(DatabaseDumpModel.TARGET_ID);
        return id == null ? null : Models.get(BackupTargetModel.class).findById(id);
    }
}
