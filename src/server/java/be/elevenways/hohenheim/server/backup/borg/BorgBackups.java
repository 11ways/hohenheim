package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.KeepRule;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageProblem;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An app's backups in a Borg repository (design BG0 module 2): the run after the capture (send, find, keep), the
 * delete of one backup, the whole read that settles rows against the repository, and the settle of a run a stopped
 * Hohenheim left.
 *
 * AIDEV-NOTE: what must not go wrong, each a rule here. A row goes COMPLETE only once a list read whole from the
 * repository with the stored id names its archive, with the id Borg gave it when it gave one ({@link #finish}); a
 * Borg that ended well is not enough. Only {@link #keep} and a person's {@link #delete} remove archives, and each
 * names them: the keep rule's (KeepRule) of this app's own complete rows of this controller, never a found one, and
 * never the last; Borg's own checkpoints ({@code <archive>.checkpoint[.N]}) of an archive of this app's own name that
 * was never finished and is not being sent, once a newer complete one stands. {@code borg prune},
 * {@code break-lock} and {@code --repair} are never run. An append-only storage removes and compacts nothing. A list
 * changes rows only when it was read whole with the lock, from the repository whose id the storage holds
 * ({@link #reconcile}). Raw text Borg, ssh or a daemon gave reaches a row or a run only masked by the storage's
 * secrets (BorgHelper.Secrets#redact, {@link #literal}).
 *
 * AIDEV-NOTE: a run is followed by its helper, never by a process of Hohenheim: the row is UPLOADING with its journal
 * (BORG_RUN: the server, the helper's name, each held copy's path) written before each exists, so a stopped or
 * killed Hohenheim leaves a helper that goes on, and the next process follows it to its end or, when it is gone, looks
 * for the archive in the repository ({@link #settleInterrupted}, {@link #settleStuck}). Held copies are removed on
 * every way out but two that leave them for a helper that may still read them: this server stopping, and a helper
 * whose daemon stopped answering, which a follower of its own takes up again.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgBackups {

    /** How long one backup's Borg may send before it is ended: a first backup of terabytes takes days. */
    static final Duration SEND_WAIT = Duration.ofDays(7);

    /** How long a list, a delete or a manifest's read may take. */
    static final Duration COMMAND_WAIT = Duration.ofMinutes(30);

    /** How long a compact may take. */
    static final Duration COMPACT_WAIT = Duration.ofHours(6);

    /** How long Borg waits for a lock another program holds before it refuses (exit 73). */
    static final String LOCK_WAIT = "600";

    /** How many archives found without a row one helper reads the manifests of. */
    static final int FOUND_PER_READ = 10;

    /** Hohenheim's archive names: the controller's token, the app's code, the start in UTC, the row's id. */
    static final Pattern OUR_NAME = Pattern.compile(
        "hohenheim-([a-z0-9]+)-([A-Z]+[0-9]+)-([0-9]{8}T[0-9]{6}Z)-([0-9]+)");

    /** A checkpoint Borg leaves of an archive it did not finish. */
    private static final Pattern CHECKPOINT = Pattern.compile("(.+)\\.checkpoint(\\.[0-9]+)?");

    /** The journal's members (InstanceBackupModel.SUMMARY_RUN). */
    static final String SERVER = "server";
    static final String HELPER = "helper";
    private static final String HELD = "held";
    /** The journal's name of the snapshot a guest held whole is held by, taken out once it is released. */
    private static final String GUEST = "guest";
    private static final String STAGING = "staging";

    /** The helper's word for a machine's sending: the state files it must find in the hold, then Borg's create. */
    private static final String CARRYING = "hohenheim-carrying";

    /** What the helper says of a state file a machine's hold lacks ({@code hohenheim-missing: PATH}). */
    private static final String MISSING = "hohenheim-missing: ";
    private static final String DATA_BYTES = "data_bytes";

    /** Who follows the helpers of runs a stopped Hohenheim left; this server's stop leaves them running. */
    private static final JobRunnerGroup.Member FOLLOWERS =
        RuntimeJobs.GROUP.member("hh-borg-follow", JobRunnerGroup.StopMode.CANCEL);

    /** The rows this process sends or follows, each with its end: never settled beside it. */
    private static final Map<Integer, CompletableFuture<Void>> FOLLOWING = new ConcurrentHashMap<>();

    /** Where a followed row's run reports, replaced when a resumed run takes it up. */
    private static final Map<Integer, AtomicReference<BackupRun>> REPORTING = new ConcurrentHashMap<>();

    private BorgBackups() {
    }

    // -- the repository a backup goes to -----------------------------------------------------------------------------

    /**
     * One saved Borg storage as a backup reaches it.
     *
     * @param serverName the server whose Docker runs its helpers: the app's
     * @param id         the repository id the storage holds; a list naming another changes nothing
     */
    public record Repository(int storageId, @NonNull String storage, @NonNull String serverName,
                             @NonNull BorgAddress address, @NonNull InetAddress pinned,
                             @NonNull OutboundUrlGuard guard, BorgHelper.@NonNull Secrets secrets, @NonNull String id,
                             boolean appendOnly, KeepRule.@NonNull Numbers keep) {

        @Override
        public @NonNull String toString() {
            return "Repository[" + this.storage + ", " + this.address.spelled() + "]";
        }
    }

    /** @return whether the storage is a Borg repository */
    public static boolean isBorg(@Nullable Row storage) {
        return storage != null && BorgStorageKind.ID.equals(HohenheimStorages.kindOf(storage));
    }

    /**
     * @return the saved Borg storage as its helpers on {@code serverName} reach it
     * @throws Violations naming what it lacks: not saved yet, or its address resolving to nothing it may reach
     */
    public static @NonNull Repository repositoryOf(@NonNull Row storage, @NonNull String serverName) {
        String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        Map<String, Object> settings = HohenheimStorages.readableSettings(storage);
        BorgAddress address = BorgStorageKind.addressOf(settings);
        String id = BorgStorageKind.textOf(RawValues.map(storage.get(BackupTargetModel.REPOSITORY))
            .get(BorgRepository.ID));
        String privateKey = BorgStorageKind.textOf(settings.get(BorgStorageKind.PRIVATE_KEY.getName()));
        String hostKey = BorgStorageKind.textOf(settings.get(BorgStorageKind.HOST_KEY.getName()));
        String passphrase = BorgStorageKind.textOf(settings.get(BorgStorageKind.PASSPHRASE.getName()));
        if (id == null || privateKey == null || hostKey == null || passphrase == null) {
            throw Violations.ofForm(words("borg_backup_not_saved").withArg("storage", name));
        }
        OutboundUrlGuard guard = StorageKinds.guardFor(HohenheimStorages.declarationOf(storage));
        InetAddress pinned = BorgRepository.pinned(address, guard);
        if (pinned == null) {
            throw Violations.ofForm(words("borg_backup_unresolved").withArg("storage", name)
                .withArg("reason", Microcopy.literal(address.host())));
        }
        return new Repository(storage.get(BackupTargetModel.ID), name, serverName, address, pinned, guard,
            new BorgHelper.Secrets(privateKey, hostKey, passphrase,
                BorgStorageKind.textOf(settings.get(BorgStorageKind.REPOSITORY_KEY.getName()))), id,
            Boolean.TRUE.equals(settings.get(BorgStorageKind.APPEND_ONLY.getName())), keepOf(settings));
    }

    /** @return the keep rule the storage's settings name: the one rule its runs keep by and its pages say */
    public static KeepRule.@NonNull Numbers keepOf(@NonNull Map<String, Object> settings) {
        return new KeepRule.Numbers(number(settings, BorgStorageKind.KEEP_DAILY.getName(), 7),
            number(settings, BorgStorageKind.KEEP_WEEKLY.getName(), 4),
            number(settings, BorgStorageKind.KEEP_MONTHLY.getName(), 3));
    }

    /** The fixed block a machine's disk images are cut into (BG8 2f): its chunker's, and its memory's measure. */
    public static final int MACHINE_BLOCK = 65536;

    /** Borg's chunker for an archive of a machine, whose disk images it reads as files (with {@code --sparse}). */
    public static final String MACHINE_CHUNKER = "fixed," + MACHINE_BLOCK;

    /** What Borg holds while it sends, beside its index of the blocks of the largest file (BG8 2f, measured). */
    private static final long MACHINE_BASE_MEMORY = 128L << 20;

    /** What Borg holds per block of the largest file it reads (BG8 2f, a line through two measured points). */
    private static final long MACHINE_BLOCK_MEMORY = 400;

    /**
     * Why an app cannot be backed up to a Borg repository at all, said before anything stops (FO144 screen 6): a
     * guest whose root or any data disk lies in a pool whose snapshots are no folder
     * ({@link IncusPools#snapshotIsFolder}, an unknown driver refused too), named the first such pool, or a machine one
     * of whose disks has no size its daemon declares or is larger than the helper's memory lets Borg read as one file.
     * A container keeping Docker's own volumes is no refusal: it stands stopped while it is sent (BG8 wave 4).
     *
     * @param guest the facts of a guest held whole, null for an app whose folders are what it keeps
     * @return the refusal, null when what it keeps can be held
     */
    public static @Nullable Microcopy captureRefusal(@NonNull Row app,
                                                     NativeSnapshotSupport.@Nullable GuestFacts guest) {
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        if (guest == null) {
            return null;
        }
        Map<String, String> held = new LinkedHashMap<>();
        held.put(guest.pool(), guest.poolDriver());
        guest.diskPools().forEach(held::putIfAbsent);
        for (Map.Entry<String, String> pool : held.entrySet()) {
            if (!IncusPools.snapshotIsFolder(pool.getValue())) {
                return words("borg_backup_refused_pool").withArg("name", name).withArg("pool", pool.getKey())
                    .withArg("driver", pool.getValue());
            }
        }
        NativeSnapshotSupport.SizedDisk largest = null;
        for (NativeSnapshotSupport.SizedDisk disk : guest.disks()) {
            if (disk.bytes() == null) {
                return words("borg_backup_machine_size_unknown").withArg("name", name).withArg("disk", disk.device());
            }
            if (largest == null || disk.bytes() > Objects.requireNonNull(largest.bytes())) {
                largest = disk;
            }
        }
        if (largest != null) {
            long bytes = Objects.requireNonNull(largest.bytes());
            long needed = Math.addExact(MACHINE_BASE_MEMORY,
                Math.multiplyExact(MACHINE_BLOCK_MEMORY, Math.ceilDiv(bytes, (long) MACHINE_BLOCK)));
            if (needed > BorgHelper.memoryBytes()) {
                return words("borg_backup_machine_memory").withArg("name", name).withArg("disk", largest.device())
                    .withArg("size", bytes).withArg("needed", needed).withArg("setting", BorgHelper.memorySetting());
            }
        }
        return null;
    }

    /**
     * One disk image of a machine's hold, as a helper binding the hold reads it.
     *
     * @param device its device in the machine's definition
     * @param inside its path inside the helper ({@code /guest/root.img}, {@code /disks/N/root.img})
     */
    public record HeldImage(@NonNull String device, @NonNull String inside) {
    }

    /**
     * What a machine's hold's images are, per image's device.
     *
     * @param written what a sparse restore of each writes (BackupManifest.GuestEntry#written)
     * @param lengths each file's length (BackupManifest.GuestEntry#lengths), which may exceed its declared size
     */
    public record HeldBytes(@NonNull Map<String, Long> written, @NonNull Map<String, Long> lengths) {
    }

    /** How long the helper reading a hold's images may take: a few extent maps, no file read. */
    private static final Duration WRITTEN_WAIT = Duration.ofMinutes(5);

    /** What the helper says of each image ({@code hohenheim-written: PATH BYTES LENGTH}). */
    private static final String WRITTEN = "hohenheim-written: ";

    /**
     * Reads what a sparse writer of each image of a machine writes, counted in the blocks it writes whole, and each
     * image's length, by a helper reading the image's allocated extents.
     *
     * A backup reads its hold's images as Borg's extract will write them ({@link #MACHINE_BLOCK}); an in-place restore
     * reads its filled stand-in's as the swap will copy them (NativeSnapshotSupport.SWAP_BLOCK).
     *
     * AIDEV-NOTE: not the file's allocated bytes alone: Borg's sparse extract writes every block of the fixed chunker
     * that holds any data whole, so a guest that wrote 4 KiB here and there writes 64 KiB for each. A figure the
     * helper does not give for every image leaves none: the restore then counts the images' lengths, as Borg lists
     * them. Never bounded by the declared size: an image may be longer than that (run 291).
     *
     * @param launch the helper binding the images at the paths {@code images} name
     * @param block  the blocks the writer of the images writes whole
     * @return each image's device to its bytes and length, null when not every image was read
     */
    public static @Nullable HeldBytes writtenBytes(@NonNull Repository repository, int instanceId,
                                                   BorgHelper.@NonNull Launch launch,
                                                   @NonNull List<HeldImage> images, long block) {
        List<String> arguments = new ArrayList<>(List.of("hohenheim-written", String.valueOf(block)));
        images.forEach(image -> arguments.add(image.inside()));
        BorgHelper.Outcome outcome;
        try {
            outcome = BorgHelper.run(repository.serverName(), repository.address(), repository.pinned(),
                repository.secrets(), arguments, launch, WRITTEN_WAIT);
        } catch (IOException unread) {
            Blast.log("BORG: the images of app", instanceId, "were not read, its restore counts their lengths -",
                unread.getMessage());
            return null;
        }
        Map<String, long[]> said = new HashMap<>();
        for (String line : outcome.output().split("\n")) {
            String[] parts = line.startsWith(WRITTEN) ? line.substring(WRITTEN.length()).strip().split(" ") : null;
            if (parts != null && parts.length == 3 && parts[1].matches("[0-9]{1,18}")
                    && parts[2].matches("[0-9]{1,18}")) {
                said.put(parts[0], new long[] {Long.parseLong(parts[1]), Long.parseLong(parts[2])});
            }
        }
        Map<String, Long> written = new LinkedHashMap<>();
        Map<String, Long> lengths = new LinkedHashMap<>();
        for (HeldImage image : images) {
            long[] bytes = said.get(image.inside());
            if (outcome.exitCode() != 0 || bytes == null) {
                Blast.log("BORG: the images of app", instanceId, "were not all read (exit", outcome.exitCode(),
                    "), its restore counts their lengths -", BorgHelper.lastLine(outcome.output()));
                return null;
            }
            written.put(image.device(), Math.min(bytes[0], bytes[1]));
            lengths.put(image.device(), bytes[1]);
        }
        return new HeldBytes(written, lengths);
    }

    /**
     * Asks the repository once before anything of the app is held: one that does not answer costs the app nothing
     * and leaves no row (FO144 4c).
     *
     * @throws Violations in the Test's words when it is not usable now
     */
    public static void requireAnswers(@NonNull Repository repository, @NonNull Row app) {
        requireAnswers(repository, String.valueOf((Object) app.get(InstanceModel.NAME)));
    }

    /**
     * {@link #requireAnswers(Repository, Row)} for what is named {@code name} (an app, a database).
     *
     * @throws Violations in the Test's words when it is not usable now
     */
    public static void requireAnswers(@NonNull Repository repository, @NonNull String name) {
        BorgRepository.Checked checked = BorgRepository.check(new BorgRepository.Settings(repository.storage(),
            repository.serverName(), repository.address(), repository.secrets().hostKeyLine(),
            repository.secrets().privateKey(), repository.secrets().passphrase(), repository.secrets().keyFile(),
            repository.id()), repository.guard());
        if (!checked.check().isUsable()) {
            StorageCheck.Step failed = checked.check().failedStep();
            StorageProblem problem = checked.check().problem();
            throw Violations.ofForm(words("borg_backup_unanswered").withArg("storage", repository.storage())
                .withArg("reason", failed != null ? failed.words() : problem != null ? problem.copy()
                    : literal(repository, checked.check().diagnostic())).withArg("name",
                    String.valueOf(name)));
        }
    }

    // -- one backup -------------------------------------------------------------------------------------------------

    /**
     * A backup's row and what it holds, journaled before anything is held.
     *
     * @param archive   the archive's name in the repository
     * @param label     the hold label of its copies ({@code borg-<row id>})
     * @param helper    its helper's name
     * @param volumes   the app's kept folders as they are to be held
     * @param folders   the folders the app owns as they are to be held
     * @param guestHold the snapshot a guest held whole is held by ({@link NativeSnapshotSupport#backupHoldName}),
     *                  null for an app whose folders are what it keeps
     */
    public record Begun(int backupId, @NonNull String archive, @NonNull String label, @NonNull String helper,
                        @NonNull List<InstanceVolumes.Planned> volumes, @NonNull List<InstanceVolumes.Planned> folders,
                        @Nullable String guestHold) {
    }

    /** What every hold label of a backup starts with, its row id after it. */
    private static final String LABEL_PREFIX = "borg-";

    /** @return the backup row a hold label names ({@link Begun#label}), null for a label no backup gives */
    public static @Nullable Integer backupOfLabel(@NonNull String label) {
        String digits = label.startsWith(LABEL_PREFIX) ? label.substring(LABEL_PREFIX.length()) : "";
        return !digits.isEmpty() && digits.length() < 10 && digits.chars().allMatch(Character::isDigit)
            ? Integer.valueOf(digits) : null;
    }

    /**
     * Writes the backup's UPLOADING row, its archive's name and its journal before the app is held: a process killed
     * from here on leaves nothing its next boot cannot name, a guest's hold among it.
     *
     * @param guest whether the app is a guest held whole as a snapshot of its own
     * @throws Violations naming a folder that cannot be held; no row is left then
     */
    public static @NonNull Begun begin(@NonNull Repository repository, int instanceId,
                                       @NonNull List<Row> ownedFolders, @NonNull Instant started, boolean guest) {
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        backup.set(InstanceBackupModel.INSTANCE_ID, instanceId);
        backup.set(InstanceBackupModel.TARGET_ID, repository.storageId());
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
        backup.set(InstanceBackupModel.STARTED_AT, started);
        Models.get(InstanceBackupModel.class).save(backup);
        int id = backup.get(InstanceBackupModel.ID);
        try {
            String code = Objects.requireNonNullElse(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(instanceId)), "AP" + instanceId);
            String archive = "hohenheim-" + ControllerIdentity.token() + "-" + code + "-" + UtcStamp.archive(started)
                + "-" + id;
            String label = LABEL_PREFIX + id;
            String guestHold = guest ? NativeSnapshotSupport.backupHoldName(id) : null;
            List<InstanceVolumes.Planned> volumes = InstanceVolumes.plannedHolds(instanceId, repository.serverName(),
                label);
            List<InstanceVolumes.Planned> folders = SharedFolders.plannedHolds(ownedFolders, label);
            Row server = Models.get(HostModel.class).findByName(repository.serverName());
            String helper = BorgHelper.backupHandle(server == null ? 0 : server.get(HostModel.ID), id);
            List<String> held = new ArrayList<>();
            volumes.forEach(planned -> held.add(planned.copyPath()));
            folders.forEach(planned -> held.add(planned.copyPath()));
            Map<String, Object> journal = new LinkedHashMap<>();
            journal.put(SERVER, repository.serverName());
            journal.put(HELPER, helper);
            journal.put(HELD, held);
            if (guestHold != null) {
                journal.put(GUEST, guestHold);
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put(InstanceBackupModel.SUMMARY_RUN, journal);
            // Who asked for it: a schedule's step said as such (the run's own identity, never guessed from the time),
            // else whom the work is attributed to as the activity log names it (ExecutionIdentity.attributedPrincipal):
            // the person who asked, the person system work runs on behalf of, or the system itself. Nothing recorded
            // only where no identity names anyone; the Backups tab's Made by (FO144 4a) then says it is not known.
            ExecutionIdentity running = ExecutionIdentity.current();
            PrincipalRef by = running == null ? null : running.attributedPrincipal();
            if (running != null && RecordSchedules.isScheduleWork(running)) {
                summary.put(InstanceBackupModel.SUMMARY_MADE_BY_SCHEDULE, true);
            } else if (by != null) {
                summary.put(InstanceBackupModel.SUMMARY_MADE_BY, by.key());
            }
            backup.set(InstanceBackupModel.REMOTE_KEY, archive);
            backup.set(InstanceBackupModel.SUMMARY, summary);
            Models.get(InstanceBackupModel.class).saveWritten(backup);
            FOLLOWING.put(id, new CompletableFuture<>());
            return new Begun(id, archive, label, helper, volumes, folders, guestHold);
        } catch (RuntimeException unplanned) {
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(id)).delete();
            throw unplanned;
        }
    }

    /**
     * What the capture hands to the sending, once the app's claim is let go.
     *
     * @param held      the app's copies, removed when the sending ends
     * @param files     what is put into the helper before it starts: the manifest and the program file
     * @param staging   the controller's folder those files lie in, removed once they were put
     * @param summary   the row's summary as the manifest gives it, with how the app was held still
     * @param dataBytes what the app's folders held, as their storage counts them; null when one could not say
     * @param took      how the app was held still, said by the run; null when nothing was held still
     * @param machine   the paths inside its helper of the firmware and TPM state files a machine's bound hold must
     *                  carry ({@code GuestFacts.stateFiles}), null for an archive of anything but a machine
     * @param volumes   the app's own Docker volumes by their daemon names to {@code /volumes/<position>}, read by name
     *                  while the app stands stopped; empty for every other app
     */
    public record Capture(@NonNull Repository repository, @NonNull Begun begun, int instanceId,
                          @NonNull String appName, InstanceVolumes.@NonNull Held held,
                          @NonNull Map<String, String> binds, @NonNull Map<String, Path> files, @Nullable Path staging,
                          @NonNull Map<String, Object> summary, @Nullable Long dataBytes, @NonNull Instant heldAt,
                          @Nullable Microcopy took, @Nullable List<String> machine,
                          @NonNull Map<String, String> volumes) {
    }

    /**
     * Ends a capture that failed before its sending: its copies removed by the journal, its row FAILED in the words
     * the caller is refused in, or gone when nobody waits on it.
     */
    public static void captureFailed(int backupId, boolean keepsFailed, @NonNull Microcopy why) {
        try {
            Row row = Models.get(InstanceBackupModel.class).findById(backupId);
            if (row != null) {
                removeHeld(row);
                if (keepsFailed) {
                    failRow(row, why);
                } else {
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(backupId)).delete();
                }
            }
        } finally {
            ended(backupId);
        }
    }

    /**
     * Sends the held copies as one archive, finds it in the repository, then keeps what the storage keeps: the run
     * the caller's repository turn ({@link BorgRuns#writing}) holds, the app's claim let go.
     *
     * AIDEV-NOTE: a restore's fresh backup ({@code keepsFailed} false) leaves the keep rule to the next backup: the
     * rule would remove the very archive the restore reads, which a backup made the same day supersedes (found on
     * Daystrom 2026-12-19: Borg answered "does not exist" to the in-place fill right after).
     *
     * @param keepsFailed whether a failed send leaves its failed row and the keep rule runs after a complete one; false
     *                    for a restore's fresh backup
     * @return the backup's row id, COMPLETE
     * @throws Violations naming why it is not complete; its row FAILED, or still UPLOADING when the repository could
     *                    not be read to find it (the next backup to the storage looks again)
     */
    public static int send(@NonNull Capture capture, @NonNull BackupRun run, boolean keepsFailed) {
        Repository repository = capture.repository();
        int id = capture.begun().backupId();
        run.following(id);
        REPORTING.put(id, new AtomicReference<>(run));
        boolean letGo = false;
        boolean refollow = false;
        try {
            run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_snapshot_taken").withArg("count",
                capture.binds().size() + capture.volumes().size()).withArg("at", capture.heldAt()));
            // Said once the snapshot established it: the app kept running for it, so it runs while this sends.
            Microcopy lead = InstanceBackups.leadOf(capture.summary(), capture.appName());
            if (lead != null) {
                run.lead(lead);
            }
            journalCaptured(id, capture.summary(), capture.dataBytes());
            List<String> arguments = new ArrayList<>();
            if (capture.machine() != null) {
                // A machine's firmware variables and TPM state are checked in its bound hold before Borg reads it: an
                // archive never lacks them silently (the helper's hohenheim-carrying).
                arguments.add(CARRYING);
                arguments.addAll(capture.machine());
                arguments.add("--");
            }
            arguments.addAll(List.of("create", "--json", "--log-json", "--progress",
                "--compression", "zstd,3", "--numeric-ids", "--lock-wait", LOCK_WAIT));
            if (capture.machine() != null) {
                // Its disks are raw images read as files: fixed blocks find a changed block again where it lay, and
                // their holes are read as holes (BG8 2c).
                arguments.addAll(List.of("--chunker-params", MACHINE_CHUNKER, "--sparse"));
            }
            arguments.addAll(List.of(BorgHelper.ARCHIVE_PREFIX + capture.begun().archive(), "hohenheim"));
            // Each top folder the binds fill (guest, disks, data, shared, volumes), once, in the order they were bound.
            Set<String> tops = new LinkedHashSet<>();
            List<String> bound = new ArrayList<>(capture.binds().values());
            bound.addAll(capture.volumes().values());
            for (String target : bound) {
                tops.add(target.substring(1).split("/", 2)[0]);
            }
            arguments.addAll(tops);
            BorgHelper.Outcome outcome;
            try {
                BorgHelper.start(repository.serverName(), repository.address(), repository.pinned(),
                    repository.secrets(), arguments, new BorgHelper.Launch(capture.instanceId(),
                        capture.begun().label(), capture.binds(), capture.files(), id, "/", capture.volumes()),
                    capture.begun().helper());
            } catch (IOException notStarted) {
                capture.held().close();
                throw ended(id, keepsFailed, run, words("borg_backup_not_started").withArg("server",
                    repository.serverName()).withArg("reason", literal(repository, notStarted.getMessage())));
            } finally {
                // What was put into the helper is no longer needed here, whatever came of it.
                deleteStaging(capture.staging());
            }
            AtomicReference<BackupRun> reporting = REPORTING.get(id);
            // A Stop is offered while Borg sends, the one thing a TERM ends; never once it ended (find and keep).
            OperationCall.StopListening listening = run.onStop(() -> BorgHelper.stop(repository.serverName(),
                capture.begun().helper()));
            try {
                outcome = BorgHelper.follow(repository.serverName(), capture.begun().helper(), SEND_WAIT,
                    watch(reporting, capture.dataBytes())).redactedBy(repository.secrets());
            } catch (InterruptedException stopping) {
                // This server stops: its helper goes on with the copies it reads; the next process follows it.
                Thread.currentThread().interrupt();
                letGo = true;
                throw Violations.ofForm(words("borg_backup_let_go"));
            } catch (IOException unread) {
                // Its helper may still read the copies: they stay, and a follower of its own takes it up again. A
                // stop asked meanwhile is not known to have ended it: the run says so, neither stopped nor failed.
                letGo = true;
                refollow = true;
                Microcopy unfollowed = words("borg_backup_unfollowed").withArg("reason",
                    literal(repository, unread.getMessage()));
                if (run.stopAsked()) {
                    throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "A stopped backup's helper was not"
                        + " seen to end", words("borg_backup_stop_unknown").withArg("reason",
                        literal(repository, unread.getMessage())));
                }
                throw Violations.ofForm(unfollowed);
            } finally {
                listening.close();
            }
            capture.held().close();
            Row sent = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(id));
            String guestHold = guestHoldOf(sent);
            removeHeld(sent, false);
            try {
                return finish(repository, id, capture.appName(), outcome, run, keepsFailed, keepsFailed);
            } finally {
                // Only once its archive was looked for in a whole list (BG8 2d): a guest's hold goes whatever it said.
                releaseGuest(capture.instanceId(), guestHold);
            }
        } finally {
            if (!letGo) {
                capture.held().close();
                ended(id);
            } else {
                FOLLOWING.remove(id);
                if (refollow) {
                    follow(id, Db.currentOrDefault());
                }
            }
            REPORTING.remove(id);
        }
    }

    /** @return the watch that tells a run how far its Borg read and what it added, and asks it for a stop */
    private static BorgHelper.@NonNull Watch watch(@NonNull AtomicReference<BackupRun> reporting,
                                                   @Nullable Long dataBytes) {
        return new BorgHelper.Watch() {
            @Override
            public void said(@NonNull String line) {
                Map<String, Object> progress = jsonLine(line);
                if (!"archive_progress".equals(progress.get("type"))
                        || !(progress.get("original_size") instanceof Number read)) {
                    return;
                }
                // An unknown size stays unknown: a line without what Borg added says only what it read.
                Long added = progress.get("deduplicated_size") instanceof Number number ? number.longValue() : null;
                boolean ofTotal = dataBytes != null && dataBytes > 0;
                Microcopy said = HohenheimMicrocopy.INSTANCE.of(added == null
                    ? ofTotal ? "back_up_reading_of" : "back_up_reading"
                    : ofTotal ? "back_up_sending_of" : "back_up_sending").withArg("read", read.longValue());
                if (ofTotal) {
                    said = said.withArg("total", dataBytes);
                }
                reporting.get().progress(added == null ? said : said.withArg("added", added));
            }

            @Override
            public boolean stopAsked() {
                return reporting.get().stopAsked();
            }
        };
    }

    /**
     * Judges how a backup's Borg ended, finds its archive, then runs the keep rule.
     *
     * @param outcome how its helper ended, null when nobody saw it end (it was gone when followed again)
     * @param keeps   whether the keep rule runs after it is complete (a live run; a settle leaves it to the next)
     */
    private static int finish(@NonNull Repository repository, int id, @NonNull String appName,
                              BorgHelper.@Nullable Outcome outcome, @NonNull BackupRun run, boolean keepsFailed,
                              boolean keeps) {
        Map<String, Object> made = new LinkedHashMap<>();
        if (outcome != null) {
            if (outcome.stopped() && run.stopAsked() && outcome.exitCode() != 0) {
                // A person's stop ended Borg before it made the archive: no backup, so no failed one either. Its row
                // goes; what Borg wrote of it stays in the repository until the next backup's keep step removes it.
                Row stopped = Models.get(InstanceBackupModel.class).findById(id);
                if (stopped != null) {
                    removeHeld(stopped);
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(id)).delete();
                }
                throw OperationRuns.stopped(words("borg_backup_stopped"));
            }
            if (outcome.stopped() && !run.stopAsked()) {
                throw ended(id, keepsFailed, run, words("borg_backup_too_long").withArg("days", SEND_WAIT.toDays()));
            }
            if (outcome.killedForMemory()) {
                throw ended(id, keepsFailed, run, words("borg_backup_memory").withArg("setting",
                    BorgHelper.memorySetting()));
            }
            int exit = outcome.exitCode();
            if (exit != 0 && exit != 1 && (exit < 100 || exit > 127)) {
                throw ended(id, keepsFailed, run, failureWords(outcome));
            }
            Map<String, Object> answer = RawValues.map(parse(outcome.output()));
            Map<String, Object> archive = RawValues.map(answer.get("archive"));
            Map<String, Object> stats = RawValues.map(archive.get("stats"));
            if (archive.get("id") instanceof String archiveId) {
                made.put(InstanceBackupModel.SUMMARY_ARCHIVE_ID, archiveId);
            }
            if (stats.get("deduplicated_size") instanceof Number added) {
                made.put(InstanceBackupModel.SUMMARY_ADDED_BYTES, added.longValue());
            }
            if (stats.get("nfiles") instanceof Number files) {
                made.put(InstanceBackupModel.SUMMARY_FILES, files.longValue());
            }
            if (exit != 0) {
                made.put(InstanceBackupModel.SUMMARY_WARNINGS, messagesOf(outcome.errors()));
            }
            // What Borg added is said only as it counted it: one it did not count is no zero.
            run.stepDone(stats.get("original_size") instanceof Number read && stats.get("nfiles") instanceof Number n
                    && made.get(InstanceBackupModel.SUMMARY_ADDED_BYTES) instanceof Number added
                ? HohenheimMicrocopy.INSTANCE.of("back_up_sent").withArg("read", read.longValue())
                    .withArg("files", n.longValue()).withArg("added", added.longValue())
                : HohenheimMicrocopy.INSTANCE.of("back_up_sent_unmeasured"));
        } else {
            run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_sent_unmeasured"));
        }
        Listing listing;
        try {
            listing = listWhole(repository);
        } catch (IOException unread) {
            // Neither made nor failed: told as unknown, looked for again at the next backup to this storage.
            Microcopy unknown = words("borg_backup_unfound_yet").withArg("reason",
                literal(repository, unread.getMessage()));
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(id))
                .assign(InstanceBackupModel.ERROR, StoredRefusalWords.line(unknown)).updateAll();
            run.stepUndone(unknown);
            throw Violations.ofForm(unknown);
        }
        Row row = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(id), "its row is ours");
        String name = row.get(InstanceBackupModel.REMOTE_KEY);
        Listing.Archive found = listing.archives().get(name);
        Object wanted = made.get(InstanceBackupModel.SUMMARY_ARCHIVE_ID);
        if (found == null || wanted != null && !wanted.equals(found.id())) {
            throw ended(id, keepsFailed, run, words(outcome == null ? "borg_backup_interrupted_gone"
                : "borg_backup_not_found"));
        }
        made.putIfAbsent(InstanceBackupModel.SUMMARY_ARCHIVE_ID, found.id());
        complete(row, made);
        run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_found"));
        reconcile(repository, listing);
        if (keeps) {
            keep(repository, row.get(InstanceBackupModel.INSTANCE_ID), appName, listing, run);
        } else {
            run.stepSkipped();
        }
        run.outcome(InstanceBackups.doneOutcome(row, appName, run.took()));
        return id;
    }

    /** Writes a found archive's row COMPLETE with what its run measured, its journal taken out. */
    private static void complete(@NonNull Row row, @NonNull Map<String, Object> made) {
        Map<String, Object> summary = new LinkedHashMap<>(RawValues.map(row.get(InstanceBackupModel.SUMMARY)));
        Map<String, Object> journal = RawValues.map(summary.remove(InstanceBackupModel.SUMMARY_RUN));
        summary.putAll(made);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        row.set(InstanceBackupModel.SUMMARY, summary);
        row.set(InstanceBackupModel.ERROR, null);
        if (journal.get(DATA_BYTES) instanceof Number bytes) {
            row.set(InstanceBackupModel.SIZE_BYTES, bytes.longValue());
        }
        row.set(InstanceBackupModel.FINISHED_AT, Now.instant());
        Models.get(InstanceBackupModel.class).saveWrittenUnlessGone(row);
    }

    /** Fails a backup's row in words, tells its run, and answers the refusal its caller throws. */
    private static @NonNull Violations ended(int id, boolean keepsFailed, @NonNull BackupRun run,
                                             @NonNull Microcopy why) {
        Row row = Models.get(InstanceBackupModel.class).findById(id);
        if (row != null) {
            removeHeld(row);
            if (keepsFailed) {
                failRow(row, why);
            } else {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(id)).delete();
            }
        }
        run.stepUndone(why);
        return Violations.ofForm(why);
    }

    private static void failRow(@NonNull Row row, @NonNull Microcopy why) {
        Map<String, Object> summary = new LinkedHashMap<>(RawValues.map(row.get(InstanceBackupModel.SUMMARY)));
        summary.remove(InstanceBackupModel.SUMMARY_RUN);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
        row.set(InstanceBackupModel.ERROR, StoredRefusalWords.line(why));
        row.set(InstanceBackupModel.SUMMARY, summary);
        row.set(InstanceBackupModel.FINISHED_AT, Now.instant());
        Models.get(InstanceBackupModel.class).saveWrittenUnlessGone(row);
    }

    /**
     * Keeps the summary the capture gave and what the folders held in the row's journal, for a settle to complete; an
     * unknown size is left out, so the completed row's size stays unknown, never zero. Who asked for the backup, as
     * its start wrote it, stays.
     */
    private static void journalCaptured(int id, @NonNull Map<String, Object> captured, @Nullable Long dataBytes) {
        Row row = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(id), "its row is ours");
        Map<String, Object> begun = RawValues.map(row.get(InstanceBackupModel.SUMMARY));
        Map<String, Object> summary = new LinkedHashMap<>(captured);
        for (String asker : InstanceBackupModel.SUMMARY_ASKER) {
            if (begun.containsKey(asker)) {
                summary.put(asker, begun.get(asker));
            }
        }
        Map<String, Object> journal = new LinkedHashMap<>(RawValues.map(begun.get(InstanceBackupModel.SUMMARY_RUN)));
        if (dataBytes != null) {
            journal.put(DATA_BYTES, dataBytes);
        }
        summary.put(InstanceBackupModel.SUMMARY_RUN, journal);
        row.set(InstanceBackupModel.SUMMARY, summary);
        Models.get(InstanceBackupModel.class).saveWritten(row);
    }

    /** Removes the copies and the guest's hold a row's journal names; one not removed stays named there. */
    private static void removeHeld(@NonNull Row row) {
        removeHeld(row, true);
    }

    /**
     * Removes the copies a row's journal names, and its guest's hold with {@code guestToo}; one not removed stays
     * named there.
     */
    private static void removeHeld(@NonNull Row row, boolean guestToo) {
        Map<String, Object> summary = RawValues.map(row.get(InstanceBackupModel.SUMMARY));
        Map<String, Object> journal = RawValues.map(summary.get(InstanceBackupModel.SUMMARY_RUN));
        List<String> held = new ArrayList<>();
        for (Object path : RawValues.list(journal.get(HELD))) {
            held.add(String.valueOf(path));
        }
        Map<String, Object> next = new LinkedHashMap<>(journal);
        boolean changed = false;
        if (!held.isEmpty() && journal.get(SERVER) instanceof String server) {
            next.put(HELD, InstanceVolumes.removeHeld(server, held));
            changed = true;
        }
        if (guestToo && releaseGuest(row.get(InstanceBackupModel.INSTANCE_ID), guestHoldOf(row))) {
            next.remove(GUEST);
            changed = true;
        }
        if (!changed) {
            return;
        }
        Map<String, Object> written = new LinkedHashMap<>(summary);
        written.put(InstanceBackupModel.SUMMARY_RUN, next);
        row.set(InstanceBackupModel.SUMMARY, written);
        Models.get(InstanceBackupModel.class).saveWrittenUnlessGone(row);
    }

    /** @return the snapshot a row's journal holds its guest by, null for none */
    private static @Nullable String guestHoldOf(@NonNull Row row) {
        Map<String, Object> journal = RawValues.map(RawValues.map(row.get(InstanceBackupModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_RUN));
        return journal.get(GUEST) instanceof String hold ? hold : null;
    }

    /**
     * Releases a guest's hold; one that could not be released is said in the log and left, for the next backup of
     * the guest to remove ({@link InstanceBackups#sweepGuestHolds}).
     *
     * @return whether it is gone; false for none named
     */
    private static boolean releaseGuest(@Nullable Integer instanceId, @Nullable String hold) {
        if (instanceId == null || hold == null) {
            return false;
        }
        try {
            InstanceBackups.releaseGuestHold(instanceId, hold);
            return true;
        } catch (IOException | RuntimeException notReleased) {
            Blast.log("BORG: the hold", hold, "of instance", instanceId, "was not released -",
                notReleased.getMessage());
            return false;
        }
    }

    private static void deleteStaging(@Nullable Path staging) {
        if (staging != null) {
            FileTrees.deleteQuietly(staging);
        }
    }

    /** A row this process sent or followed ended. */
    private static void ended(int id) {
        CompletableFuture<Void> following = FOLLOWING.remove(id);
        if (following != null) {
            following.complete(null);
        }
    }

    // -- the keep rule ---------------------------------------------------------------------------------------------

    /**
     * Removes what the storage no longer keeps of one app: the archives the keep rule names of this app's own
     * complete rows of this controller, and this app's checkpoints older than its newest complete backup; then gives
     * the room back. A failure is said on the run and left for the next backup, never thrown over the one just made.
     */
    private static void keep(@NonNull Repository repository, @Nullable Integer instanceId, @NonNull String appName,
                             @NonNull Listing listing, @NonNull BackupRun run) {
        if (repository.appendOnly() || instanceId == null) {
            run.stepSkipped();
            return;
        }
        List<Row> complete = ownComplete(repository.storageId(), instanceId);
        List<KeepRule.Made<Integer>> made = new ArrayList<>();
        Map<Integer, Row> byId = new LinkedHashMap<>();
        for (Row row : complete) {
            Instant at = madeAt(row);
            if (at != null) {
                made.add(new KeepRule.Made<>(row.get(InstanceBackupModel.ID), at));
                byId.put(row.get(InstanceBackupModel.ID), row);
            }
        }
        List<Integer> removedIds = KeepRule.removed(made, repository.keep(), OfficeZone.office());
        List<String> names = new ArrayList<>();
        List<Instant> dates = new ArrayList<>();
        for (Integer removed : removedIds) {
            Row row = byId.get(removed);
            names.add(row.get(InstanceBackupModel.REMOTE_KEY));
            dates.add(madeAt(row));
        }
        List<String> ownPrefixes = ownPrefixes(instanceId);
        Instant newest = made.stream().map(KeepRule.Made::at).max(Instant::compareTo).orElse(null);
        Set<String> sending = sendingNames(repository.storageId());
        for (Listing.Archive archive : listing.archives().values()) {
            if (newest != null && archive.start() != null && archive.start().isBefore(newest)
                    && ownPrefixes.stream().anyMatch(own -> ownUnfinishedCheckpoint(archive.name(), own, listing,
                        sending))) {
                names.add(archive.name());
            }
        }
        if (names.isEmpty()) {
            run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_kept_all").withArg("app", appName));
            return;
        }
        Microcopy failed = removeArchives(repository, names);
        if (failed != null) {
            run.stepUndone(failed);
            return;
        }
        if (!removedIds.isEmpty()) {
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.in(removedIds)).delete();
        }
        Microcopy notCompacted = compact(repository);
        if (notCompacted != null) {
            run.stepUndone(notCompacted);
            return;
        }
        run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_removed").withArg("count", removedIds.size())
            .withArg("app", appName).withArg("dates", datesOf(dates))
            .withArg("checkpoints", names.size() - removedIds.size()));
    }

    /**
     * @return what the next backup of an app removes from its storage by the keep rule, its rows oldest first; none
     *         for an append-only storage or one that keeps everything
     */
    public static @NonNull List<Row> removedByNext(@NonNull Row storage, int instanceId, @NonNull Instant next) {
        Map<String, Object> settings = HohenheimStorages.readableSettings(storage);
        if (Boolean.TRUE.equals(settings.get(BorgStorageKind.APPEND_ONLY.getName()))) {
            return List.of();
        }
        KeepRule.Numbers numbers = new KeepRule.Numbers(number(settings, BorgStorageKind.KEEP_DAILY.getName(), 7),
            number(settings, BorgStorageKind.KEEP_WEEKLY.getName(), 4),
            number(settings, BorgStorageKind.KEEP_MONTHLY.getName(), 3));
        Map<Integer, Row> byId = new LinkedHashMap<>();
        List<KeepRule.Made<Integer>> made = new ArrayList<>();
        for (Row row : ownComplete(storage.get(BackupTargetModel.ID), instanceId)) {
            Instant at = madeAt(row);
            if (at != null) {
                made.add(new KeepRule.Made<>(row.get(InstanceBackupModel.ID), at));
                byId.put(row.get(InstanceBackupModel.ID), row);
            }
        }
        List<Row> removed = new ArrayList<>();
        for (Integer id : KeepRule.removedAfterNext(made, next, numbers, OfficeZone.office())) {
            removed.add(byId.get(id));
        }
        return removed;
    }

    /**
     * @return what the next backup of an app will remove from its storage ({@link #removedByNext}), in the words its
     *         run's keep step says before it runs ("Will remove 1 backup of Shop: 08-11-2026 04:12"); null when it
     *         removes nothing
     */
    public static @Nullable Microcopy removesNext(@NonNull Row storage, int instanceId, @NonNull String appName,
                                                 @NonNull Instant next) {
        List<Instant> dates = new ArrayList<>();
        for (Row removed : removedByNext(storage, instanceId, next)) {
            dates.add(madeAt(removed));
        }
        return dates.isEmpty() ? null : HohenheimMicrocopy.INSTANCE.of("back_up_step_keep_plan")
            .withArg("count", dates.size()).withArg("app", appName).withArg("dates", datesOf(dates));
    }

    /** THE rows the keep rule sees ({@link BorgLedger#ownComplete}). */
    private static @NonNull List<Row> ownComplete(int storageId, int instanceId) {
        return BorgLedger.APPS.ownComplete(storageId, instanceId);
    }

    /** @return when a backup was made: its start, as its archive's name carries it */
    private static @Nullable Instant madeAt(@NonNull Row row) {
        Instant started = row.get(InstanceBackupModel.STARTED_AT);
        return started != null ? started : row.get(InstanceBackupModel.CREATED_AT);
    }

    /**
     * @return the starts of every archive name of this app made by this controller: one per code it has or had, for a
     *     server that joined a master gave it another one and its older archives keep their names
     */
    private static @NonNull List<String> ownPrefixes(int instanceId) {
        String key = String.valueOf(instanceId);
        List<String> codes = new ArrayList<>(List.of(Objects.requireNonNullElse(
            RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, key), "AP" + instanceId)));
        // A former code another app has by now starts that app's archives, never this one's.
        RecordCodes.formerCodesUnjudged(InstanceModel.MODEL_ID, List.of(key)).getOrDefault(key, List.of()).stream()
            .filter(code -> key.equals(RecordCodes.keyOfCode(InstanceModel.MODEL_ID, code))).forEach(codes::add);
        return codes.stream().map(code -> "hohenheim-" + ControllerIdentity.token() + "-" + code + "-").toList();
    }

    /**
     * @return whether a name is Borg's checkpoint of an archive of Hohenheim's whole name form for this app, an
     *         archive the list does not hold (never finished) and no row is sending now
     */
    static boolean ownUnfinishedCheckpoint(@NonNull String name, @NonNull String ownPrefix,
                                                   @NonNull Listing listing, @NonNull Set<String> sending) {
        Matcher checkpoint = CHECKPOINT.matcher(name);
        if (!checkpoint.matches()) {
            return false;
        }
        String archive = checkpoint.group(1);
        return archive.startsWith(ownPrefix) && OUR_NAME.matcher(archive).matches()
            && !listing.archives().containsKey(archive) && !sending.contains(archive);
    }

    /** @return the archive names of this storage's rows still sending */
    private static @NonNull Set<String> sendingNames(int storageId) {
        Set<String> names = new LinkedHashSet<>();
        for (Row row : Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.TARGET_ID.eq(storageId))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).all()) {
            String name = row.get(InstanceBackupModel.REMOTE_KEY);
            if (name != null) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Deletes exactly the named archives: the caller holds the repository's turn, and gives their room back after
     * ({@link #compact}).
     *
     * @return why it did not, null when they are gone
     */
    static @Nullable Microcopy removeArchives(@NonNull Repository repository, @NonNull List<String> names) {
        List<String> arguments = new ArrayList<>(List.of("delete", "--lock-wait", LOCK_WAIT, BorgHelper.REPOSITORY));
        arguments.addAll(names);
        try {
            BorgHelper.Outcome deleted = BorgHelper.run(repository.serverName(), repository.address(),
                repository.pinned(), repository.secrets(), arguments, COMMAND_WAIT);
            if (deleted.exitCode() != 0 && deleted.exitCode() != 1) {
                return words("borg_keep_failed").withArg("names", String.join(", ", names))
                    .withArg("reason", failureWords(deleted));
            }
            return null;
        } catch (IOException notRun) {
            return words("borg_keep_failed").withArg("names", String.join(", ", names))
                .withArg("reason", literal(repository, notRun.getMessage()));
        }
    }

    /** @return why the repository did not give the room of removed archives back, null when it did */
    static @Nullable Microcopy compact(@NonNull Repository repository) {
        try {
            BorgHelper.Outcome compacted = BorgHelper.run(repository.serverName(), repository.address(),
                repository.pinned(), repository.secrets(), List.of("compact", "--lock-wait", LOCK_WAIT,
                    BorgHelper.REPOSITORY), COMPACT_WAIT);
            return compacted.exitCode() == 0 || compacted.exitCode() == 1 ? null
                : words("borg_compact_failed").withArg("reason", failureWords(compacted));
        } catch (IOException notRun) {
            return words("borg_compact_failed").withArg("reason", literal(repository, notRun.getMessage()));
        }
    }

    /** @return the dates of removed backups as one list, each in its reader's own form */
    static @NonNull Microcopy datesOf(@NonNull List<Instant> dates) {
        List<Microcopy> written = new ArrayList<>();
        for (Instant at : dates) {
            if (at != null) {
                written.add(HohenheimMicrocopy.INSTANCE.of("back_up_removed_at").withArg("at", at));
            }
        }
        return Microcopy.list(written);
    }

    // -- one backup removed by a person ------------------------------------------------------------------------------

    /**
     * Removes one backup from its repository, then its row ({@link BorgLedger#delete}).
     *
     * @throws Violations when it is being sent, the storage takes new backups only, or the repository refused
     */
    public static void delete(@NonNull Row backup, @NonNull Row storage) {
        Integer instanceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        BorgLedger.APPS.delete(backup, () -> repositoryOf(storage, serverOf(instanceId == null ? null
                : Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(instanceId)).first())),
            FOLLOWING.containsKey((Integer) backup.get(InstanceBackupModel.ID)));
    }

    /**
     * The server whose Docker runs an app's helpers: its own; for a guest on an Incus record, the Docker record of
     * its machine (an Incus record has no Docker in HostService); this one's for an app that is gone.
     *
     * AIDEV-NOTE: the machine's Docker record is never guessed. The controller's own record answers for the
     * controller's machine (every local record addresses its one daemon); elsewhere exactly one Docker record of the
     * machine must exist: none or several are refused in words before anything is held.
     *
     * @throws Violations {@code borg_backup_no_docker} or {@code borg_backup_docker_ambiguous}
     */
    public static @NonNull String serverOf(@Nullable Row app) {
        Integer serverId = app == null ? null : app.get(InstanceModel.HOST_ID);
        if (serverId == null) {
            return HostModel.LOCAL_HOST_NAME;
        }
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            return HostModel.nameOf(serverId);
        }
        return helperServerOf(server, String.valueOf((Object) app.get(InstanceModel.NAME)));
    }

    /**
     * {@link #serverOf}'s rule for a server record: itself, or for an Incus record the one Docker record of its machine.
     *
     * @param name the app the refusal names
     * @throws Violations {@code borg_backup_no_docker} or {@code borg_backup_docker_ambiguous}
     */
    public static @NonNull String helperServerOf(@NonNull Row server, @NonNull String name) {
        if (!HostModel.isIncus(server)) {
            return String.valueOf((Object) server.get(HostModel.NAME));
        }
        int controllerId = HostModel.localHostId();
        List<Row> dockers = new ArrayList<>();
        for (Row record : ServerMachines.recordsOf(server)) {
            if (HostModel.runsDocker(record)) {
                if (Objects.equals(record.get(HostModel.ID), controllerId)) {
                    return String.valueOf((Object) record.get(HostModel.NAME));
                }
                dockers.add(record);
            }
        }
        if (dockers.size() == 1) {
            return String.valueOf((Object) dockers.getFirst().get(HostModel.NAME));
        }
        List<String> names = new ArrayList<>();
        dockers.forEach(record -> names.add(ServerPrograms.nameOf(record, controllerId)));
        throw Violations.ofForm(words(dockers.isEmpty() ? "borg_backup_no_docker" : "borg_backup_docker_ambiguous")
            .withArg("name", name)
            .withArg("server", ServerPrograms.nameOf(server, controllerId))
            .withArg("servers", String.join(", ", names)));
    }

    /** @return whether a backup of the app is being sent: an UPLOADING row on a Borg storage */
    public static boolean sending(int instanceId) {
        for (Row row : Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).all()) {
            Integer storage = row.get(InstanceBackupModel.TARGET_ID);
            if (storage != null && isBorg(Models.get(BackupTargetModel.class).findById(storage))) {
                return true;
            }
        }
        return false;
    }

    /** @return whether this process sends the backup now, or follows the helper an earlier process left sending it */
    public static boolean follows(int backupId) {
        return FOLLOWING.containsKey(backupId);
    }

    // -- reading the repository ------------------------------------------------------------------------------------

    /**
     * A repository's list as Borg gave it whole.
     *
     * @param id       the repository's id as it answered
     * @param archives every archive by its name
     */
    record Listing(@NonNull String id, @NonNull Map<String, Archive> archives) {

        /** One archive: its name, its id and when it began. */
        record Archive(@NonNull String name, @NonNull String id, @Nullable Instant start) {
        }
    }

    /**
     * Lists the repository with its lock, read whole, Borg's checkpoints included: the only read that may change
     * rows.
     *
     * AIDEV-NOTE: {@code --consider-checkpoints}: since Borg 1.2 a list hides checkpoint archives, and the keep rule
     * removes this app's own unfinished ones from it.
     *
     * @throws IOException when Borg did not run, did not answer whole, or another repository answered
     */
    static @NonNull Listing listWhole(@NonNull Repository repository) throws IOException {
        BorgHelper.Outcome listed = BorgRuns.reading(repository.address(), () -> BorgHelper.run(
            repository.serverName(), repository.address(), repository.pinned(), repository.secrets(),
            List.of("list", "--json", "--consider-checkpoints", "--lock-wait", LOCK_WAIT, BorgHelper.REPOSITORY),
            COMMAND_WAIT));
        if (listed.exitCode() != 0) {
            throw new IOException("borg list exited " + listed.exitCode() + ": "
                + BorgHelper.lastLine(messagesOf(listed.errors())));
        }
        Map<String, Object> answer = RawValues.map(parse(listed.output()));
        Object id = RawValues.map(answer.get("repository")).get("id");
        if (!(answer.get("archives") instanceof List<?> archives) || id == null) {
            throw new IOException("borg list answered no whole list");
        }
        if (!repository.id().equals(String.valueOf(id))) {
            throw new IOException("another repository answers at " + repository.address().spelled());
        }
        Map<String, Listing.Archive> byName = new LinkedHashMap<>();
        for (Object each : archives) {
            Map<String, Object> archive = RawValues.map(each);
            Object name = archive.get("name") != null ? archive.get("name") : archive.get("archive");
            if (name == null || archive.get("id") == null) {
                throw new IOException("borg list named an archive without its name or id");
            }
            byName.put(String.valueOf(name), new Listing.Archive(String.valueOf(name),
                String.valueOf(archive.get("id")), instantOf(archive.get("start"))));
        }
        return new Listing(String.valueOf(id), byName);
    }

    /**
     * Reads the repository whole and settles this storage's rows against it: the place a screen's read and a fresh
     * Hohenheim's first read go through. What it read of the repository's size and when stand on the storage
     * ({@link #recordRead}); a read that fails says since when the repository is silent ({@link #recordSilent}).
     *
     * @throws IOException when it could not be read whole; no row changed
     */
    public static void read(@NonNull Row storage) throws IOException {
        Repository repository = repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        try {
            // In one reading turn, list and settle together: no writer completes a row between them, which the list
            // would then not name and the settle would call gone.
            BorgRuns.reading(repository.address(), () -> {
                Listing listing = listWhole(repository);
                reconcile(repository, listing);
                recordRead(repository, listing.archives().size(), sizes(repository));
                return null;
            });
        } catch (IOException silent) {
            recordSilent(repository.storageId());
            throw silent;
        }
    }

    /**
     * {@link #read} of a saved storage on a thread of its own, once a writer's turn let it: what its Save starts; a
     * read that fails is logged and left for the next.
     */
    public static void readQuietly(int storageId) {
        if (READING.putIfAbsent(storageId, Boolean.TRUE) != null) {
            return;
        }
        Datasource datasource = Db.currentOrDefault();
        try {
            FOLLOWERS.get().fireAndForget(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BOOT,
                () -> HandlerSupport.inScope(datasource, () -> {
                    try {
                        Row storage = Models.get(BackupTargetModel.class).findById(storageId);
                        if (isBorg(storage)) {
                            read(Objects.requireNonNull(storage));
                        }
                    } catch (IOException | RuntimeException unread) {
                        Blast.log("BORG: could not read the repository of storage", storageId, "-",
                            unread.getMessage());
                    } finally {
                        READING.remove(storageId);
                    }
                })));
        } catch (RuntimeException notStarted) {
            READING.remove(storageId);
            throw notStarted;
        }
    }

    /**
     * Starts {@link #readQuietly} for a page that opens on the storage's backups (FO144 3a, 4a): the page draws the
     * rows known now at once and the fresh list joins them when read. A storage read in the last minute, being
     * read, or holding no repository yet is not read again.
     */
    public static void readForPage(@Nullable Row storage) {
        if (storage == null || !isBorg(storage)) {
            return;
        }
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        if (repository.get(BorgRepository.ID) == null) {
            return;
        }
        Instant read = instantText(repository.get(BorgRepository.READ_AT));
        if (read != null && read.isAfter(Now.instant().minus(READ_AGAIN_AFTER))) {
            return;
        }
        readQuietly(storage.get(BackupTargetModel.ID));
    }

    /** How old a storage's last whole read may be before a page opening on it reads it again. */
    private static final Duration READ_AGAIN_AFTER = Duration.ofMinutes(1);

    /** The storages being read now, so two pages opening at once start one read. */
    private static final Map<Integer, Boolean> READING = new ConcurrentHashMap<>();

    /** What Borg says of the repository's size: what it stores, and what the data of all its archives adds up to. */
    record Sizes(@Nullable Long stored, @Nullable Long data) {
    }

    /** @return the repository's sizes by {@code borg info}; each unknown that it did not answer */
    private static @NonNull Sizes sizes(@NonNull Repository repository) throws IOException {
        BorgHelper.Outcome info = BorgHelper.run(repository.serverName(), repository.address(), repository.pinned(),
            repository.secrets(), List.of("info", "--json", "--lock-wait", LOCK_WAIT, BorgHelper.REPOSITORY),
            COMMAND_WAIT);
        if (info.exitCode() != 0) {
            Blast.log("BORG: info of", repository.storage(), "exited", info.exitCode());
            return new Sizes(null, null);
        }
        Map<String, Object> stats = RawValues.map(RawValues.map(RawValues.map(parse(info.output())).get("cache"))
            .get("stats"));
        return new Sizes(stats.get("unique_csize") instanceof Number stored ? stored.longValue() : null,
            stats.get("total_size") instanceof Number data ? data.longValue() : null);
    }

    /**
     * Keeps on the storage what a whole read found: how many archives, what they store and add up to, and when; a
     * size Borg did not say is left out, never written as zero. The repository answers again: it is silent no more.
     */
    private static void recordRead(@NonNull Repository repository, int archives, @NonNull Sizes sizes) {
        updateRepository(repository.storageId(), held -> {
            held.put(BorgRepository.ARCHIVES, archives);
            held.put(BorgRepository.READ_AT, Now.instant().toString());
            held.remove(BorgRepository.SILENT_SINCE);
            putOrRemove(held, BorgRepository.STORED_BYTES, sizes.stored());
            putOrRemove(held, BorgRepository.DATA_BYTES, sizes.data());
        });
    }

    /** Keeps since when the repository does not answer a read, once: the first silent read is the time. */
    static void recordSilent(int storageId) {
        updateRepository(storageId, held -> held.putIfAbsent(BorgRepository.SILENT_SINCE, Now.instant().toString()));
    }

    /**
     * @return per storage among these whose repository does not answer, why nothing is backed up to or restored from
     *         it now ("Offsite Feeny does not answer"), in one read whatever the count; an answering one is absent
     */
    public static @NonNull Map<Integer, Microcopy> silentAmong(@NonNull Collection<Integer> storageIds) {
        Map<Integer, Microcopy> silent = new LinkedHashMap<>();
        if (storageIds.isEmpty()) {
            return silent;
        }
        for (Row storage : Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.ID.in(List.copyOf(new LinkedHashSet<>(storageIds)))).all()) {
            if (RawValues.map(storage.get(BackupTargetModel.REPOSITORY)).get(BorgRepository.SILENT_SINCE) != null) {
                silent.put(storage.get(BackupTargetModel.ID),
                    HohenheimMicrocopy.INSTANCE_BACKUP.of("borg_silent_title")
                    .withArg("storage", String.valueOf((Object) storage.get(BackupTargetModel.NAME))));
            }
        }
        return silent;
    }

    private static void putOrRemove(@NonNull Map<String, Object> held, @NonNull String key, @Nullable Long value) {
        if (value == null) {
            held.remove(key);
        } else {
            held.put(key, value);
        }
    }

    /**
     * Changes the storage's repository facts in one write that runs no record hook: a read is no change a person
     * made, so it writes no line in the storage's history.
     */
    static synchronized void updateRepository(int storageId, @NonNull Consumer<Map<String, Object>> change) {
        Row storage = Models.get(BackupTargetModel.class).find().noCache().where(BackupTargetModel.ID.eq(storageId))
            .first();
        if (storage == null) {
            return;
        }
        Map<String, Object> held = new LinkedHashMap<>(RawValues.map(storage.get(BackupTargetModel.REPOSITORY)));
        if (held.isEmpty()) {
            return;
        }
        change.accept(held);
        Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storageId))
            .assign(BackupTargetModel.REPOSITORY, held).updateAll();
    }

    /** @return an instant the repository's facts keep as text, null for none or unreadable */
    public static @Nullable Instant instantText(@Nullable Object text) {
        if (!(text instanceof String written) || written.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(written);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Settles a storage's rows against a whole list of its repository: a complete row whose archive is not there is
     * GONE (not removed by Hohenheim), and an archive of an app in Hohenheim's name form without a row becomes one,
     * found, its summary read from its own manifest; a few per read. A database's dumps settle beside (BorgDumps).
     */
    static void reconcile(@NonNull Repository repository, @NonNull Listing listing) {
        if (!repository.id().equals(listing.id())) {
            return;
        }
        BorgLedger.APPS.reconcile(repository, listing, BorgBackups::found);
        // A database's dump, its comment read for what it holds, only when it is one whole dump.
        BorgLedger.DUMPS.reconcile(repository, listing, (at, archives) -> archives.forEach(archive -> {
            Matcher name = OUR_NAME.matcher(archive.name());
            if (name.matches()) {
                BorgDumps.found(at, archive, name);
            }
        }));
    }

    /** @return the letters a record code starts with: whose kind its archive is ({@code AP} of {@code AP31}) */
    static @NonNull String codeLetters(@NonNull String code) {
        return code.replaceFirst("[0-9]+$", "");
    }

    /**
     * Makes the rows of archives found without one, each summary from the manifest it carries, read up to
     * BorgRestores.MANIFEST_LIMIT and parsed strictly; an archive whose manifest cannot be read gets a row saying
     * nothing of it but its name and time.
     */
    private static void found(@NonNull Repository repository, @NonNull List<Listing.Archive> archives) {
        Map<String, byte[]> manifests = Map.of();
        try {
            List<String> arguments = new ArrayList<>(List.of("hohenheim-files",
                String.valueOf(BorgRestores.MANIFEST_LIMIT), BackupManifest.BORG_MANIFEST_PATH));
            archives.forEach(archive -> arguments.add(BorgHelper.ARCHIVE_PREFIX + archive.name()));
            BorgHelper.Outcome read = BorgRuns.reading(repository.address(), () -> BorgHelper.run(
                repository.serverName(), repository.address(), repository.pinned(), repository.secrets(), arguments,
                BorgHelper.Launch.reading(Map.of(), 0), COMMAND_WAIT));
            if (read.exitCode() == 0) {
                manifests = BorgRestores.filesOf(read.output());
            }
        } catch (IOException | RuntimeException unread) {
            Blast.log("BORG: could not read the manifests of", archives.size(), "found archives -",
                unread.getMessage());
        }
        for (Listing.Archive archive : archives) {
            Map<String, Object> summary = new LinkedHashMap<>();
            byte[] manifest = manifests.get(archive.name());
            if (manifest != null) {
                try {
                    summary.putAll(BackupManifest.fromMap(new Dry().parse(new String(manifest,
                        java.nio.charset.StandardCharsets.UTF_8))).toSummary());
                } catch (IOException | RuntimeException unread) {
                    Blast.log("BORG: the manifest of found archive", archive.name(), "is refused -",
                        unread.getMessage());
                }
            }
            summary.put(InstanceBackupModel.SUMMARY_FOUND, true);
            summary.put(InstanceBackupModel.SUMMARY_ARCHIVE_ID, archive.id());
            Matcher name = OUR_NAME.matcher(archive.name());
            Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
            // Its app is this installation's only when this controller made it and the code still names an app here.
            if (name.matches() && ControllerIdentity.token().equals(name.group(1))) {
                String key = RecordCodes.keyOfCode(InstanceModel.MODEL_ID, name.group(2));
                if (key != null && Models.get(InstanceModel.class).findById(Integer.valueOf(key)) != null) {
                    row.set(InstanceBackupModel.INSTANCE_ID, Integer.valueOf(key));
                }
            }
            row.set(InstanceBackupModel.TARGET_ID, repository.storageId());
            row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            row.set(InstanceBackupModel.REMOTE_KEY, archive.name());
            row.set(InstanceBackupModel.STARTED_AT, archive.start());
            row.set(InstanceBackupModel.FINISHED_AT, archive.start());
            row.set(InstanceBackupModel.SUMMARY, summary);
            Models.get(InstanceBackupModel.class).save(row);
        }
    }

    // -- runs a stopped Hohenheim left -------------------------------------------------------------------------------

    /**
     * The boot settle: every backup an earlier process left sending is followed to its end, each on its own, so the
     * boot waits for none: a helper still running is followed, one that ended or is gone is looked for in its
     * repository.
     */
    public static void settleInterrupted() {
        Datasource datasource = Db.currentOrDefault();
        for (Row row : stuckRows(null)) {
            int id = row.get(InstanceBackupModel.ID);
            follow(id, datasource);
        }
    }

    /**
     * Settles, on this thread, the rows an earlier process left sending to this storage: what a backup to it does
     * first, inside its turn, so a helper killed or gone is settled before the next one runs.
     */
    public static void settleStuck(@NonNull Repository repository) {
        for (Row row : stuckRows(repository.storageId())) {
            int id = row.get(InstanceBackupModel.ID);
            CompletableFuture<Void> following = FOLLOWING.get(id);
            if (following != null) {
                continue;
            }
            CompletableFuture<Void> mine = new CompletableFuture<>();
            if (FOLLOWING.putIfAbsent(id, mine) == null) {
                try {
                    settle(id, BackupRun.SILENT);
                } finally {
                    ended(id);
                }
            }
        }
    }

    /**
     * Follows a backup's row again for its resumed run, reporting into {@code run} until it is settled; joins the
     * follower the boot settle started for it, or starts one.
     */
    public static void followAgain(int backupId, @NonNull BackupRun run) throws InterruptedException {
        REPORTING.computeIfAbsent(backupId, ignored -> new AtomicReference<>(run)).set(run);
        CompletableFuture<Void> following = follow(backupId, Db.currentOrDefault());
        try {
            following.get();
        } catch (ExecutionException failed) {
            Blast.log("BORG: following backup", backupId, "again failed -", failed.getCause());
        }
    }

    /** @return the end of the follower of one row, started now when none runs */
    private static @NonNull CompletableFuture<Void> follow(int backupId, @Nullable Datasource datasource) {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> running = FOLLOWING.putIfAbsent(backupId, mine);
        if (running != null) {
            return running;
        }
        FOLLOWERS.get().fireAndForget(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BOOT,
            () -> HandlerSupport.inScope(datasource, () -> {
                try {
                    Row row = Models.get(InstanceBackupModel.class).findById(backupId);
                    Row storage = row == null ? null : Models.get(BackupTargetModel.class)
                        .findById(row.get(InstanceBackupModel.TARGET_ID));
                    if (row == null || storage == null) {
                        return;
                    }
                    Repository repository = repositoryOf(storage, serverOf(null));
                    BorgRuns.writing(repository.address(), () -> {
                        AtomicReference<BackupRun> reporting = REPORTING.computeIfAbsent(backupId,
                            ignored -> new AtomicReference<>(BackupRun.SILENT));
                        settle(backupId, new Forwarding(reporting));
                        return null;
                    });
                } catch (RuntimeException unsettled) {
                    Blast.log("BORG: could not settle backup", backupId, "-", unsettled.getMessage());
                } finally {
                    REPORTING.remove(backupId);
                    ended(backupId);
                }
            })));
        return mine;
    }

    /**
     * Settles one row an earlier process left sending: its helper followed to its end when it is still there, its
     * copies removed, then its archive looked for; a repository that cannot be read leaves it UPLOADING, unknown.
     */
    private static void settle(int backupId, @NonNull BackupRun run) {
        Row row = Models.get(InstanceBackupModel.class).findById(backupId);
        if (row == null || !InstanceBackupModel.STATUS_UPLOADING.equals(row.get(InstanceBackupModel.STATUS))) {
            return;
        }
        Row storage = Models.get(BackupTargetModel.class).findById(row.get(InstanceBackupModel.TARGET_ID));
        if (storage == null) {
            return;
        }
        Map<String, Object> journal = RawValues.map(RawValues.map(row.get(InstanceBackupModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_RUN));
        String server = journal.get(SERVER) instanceof String text ? text : HostModel.LOCAL_HOST_NAME;
        String helper = journal.get(HELPER) instanceof String text ? text : null;
        Integer instanceId = row.get(InstanceBackupModel.INSTANCE_ID);
        Row app = instanceId == null ? null : Models.get(InstanceModel.class).find().withTrashed()
            .where(InstanceModel.ID.eq(instanceId)).first();
        String appName = app == null ? String.valueOf(backupId) : String.valueOf((Object) app.get(InstanceModel.NAME));
        Repository repository = repositoryOf(storage, server);
        BorgHelper.Outcome outcome = null;
        Boolean there = helper == null ? Boolean.FALSE : BorgHelper.exists(server, helper);
        if (there == null) {
            // Not known whether its helper still runs: neither failed nor followed, settled at a later look.
            Blast.log("BORG: could not tell whether helper", helper, "of backup", backupId, "runs; left as it is");
            return;
        }
        if (there) {
            if (BackupManifest.PAYLOAD_BORG_VOLUMES.equals(RawValues.map(row.get(InstanceBackupModel.SUMMARY))
                    .get(BackupManifest.PAYLOAD_KEY))) {
                // AIDEV-NOTE: a container's Docker volumes are read while it stands stopped; the boot's settle of the
                // app starts it again (instances.capture_restart), so what this helper reads from then on is no
                // stopped app's: it is stopped and its archive, never finished, is not found.
                BorgHelper.stop(server, helper);
            }
            OperationCall.StopListening listening = run.onStop(() -> BorgHelper.stop(server, helper));
            try {
                outcome = BorgHelper.follow(server, helper, SEND_WAIT, watch(REPORTING.computeIfAbsent(backupId,
                    ignored -> new AtomicReference<>(run)), null)).redactedBy(repository.secrets());
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException unread) {
                Blast.log("BORG: could not follow helper", helper, "-", unread.getMessage());
                return;
            } finally {
                listening.close();
            }
        }
        String guestHold = guestHoldOf(row);
        removeHeld(row, false);
        try {
            finish(repository, backupId, appName, outcome, run, true, false);
        } catch (Violations told) {
            Blast.log("BORG: settled backup", backupId, "-", StoredRefusalWords.store(told));
        } finally {
            // Looked for in a whole list first: then the guest's hold goes, whatever the list said (BG8 2d).
            releaseGuest(instanceId, guestHold);
        }
    }

    /** @return rows an earlier process left sending to a Borg storage, to one storage or any for null */
    private static @NonNull List<Row> stuckRows(@Nullable Integer storageId) {
        var query = Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING));
        if (storageId != null) {
            query = query.where(InstanceBackupModel.TARGET_ID.eq(storageId));
        }
        List<Row> stuck = new ArrayList<>();
        for (Row row : query.all()) {
            Integer target = row.get(InstanceBackupModel.TARGET_ID);
            Instant written = row.get(InstanceBackupModel.UPDATED_AT) != null
                ? row.get(InstanceBackupModel.UPDATED_AT) : row.get(InstanceBackupModel.CREATED_AT);
            if (target != null && !FOLLOWING.containsKey((Integer) row.get(InstanceBackupModel.ID))
                    && !BootSettle.writtenByThisProcess(written)
                    && isBorg(Models.get(BackupTargetModel.class).findById(target))) {
                stuck.add(row);
            }
        }
        return stuck;
    }

    /** A run that reports into whichever run follows the row now. */
    private record Forwarding(@NonNull AtomicReference<BackupRun> to) implements BackupRun {

        @Override
        public void stepDone(@NonNull Microcopy detail) {
            this.to.get().stepDone(detail);
        }

        @Override
        public void stepSkipped() {
            this.to.get().stepSkipped();
        }

        @Override
        public void stepUndone(@NonNull Microcopy why) {
            this.to.get().stepUndone(why);
        }

        @Override
        public void progress(@NonNull Microcopy line) {
            this.to.get().progress(line);
        }

        @Override
        public void lead(@NonNull Microcopy lead) {
            this.to.get().lead(lead);
        }

        @Override
        public void outcome(@NonNull Microcopy outcome) {
            this.to.get().outcome(outcome);
        }

        @Override
        public @Nullable Duration took() {
            return this.to.get().took();
        }

        @Override
        public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
            return this.to.get().onStop(listener);
        }

        @Override
        public boolean stopAsked() {
            return this.to.get().stopAsked();
        }

        @Override
        public void following(int backupId) {
            this.to.get().following(backupId);
        }
    }

    /** @return raw text Borg, ssh or the server's daemon gave, every secret of the repository masked, as words */
    static @NonNull Microcopy literal(@NonNull Repository repository, @Nullable String text) {
        return Microcopy.literal(Objects.requireNonNullElse(repository.secrets().redact(String.valueOf(text)), ""));
    }

    // -- Borg's words ------------------------------------------------------------------------------------------------

    /** @return why a command failed, in words by its exit code and what Borg said */
    static @NonNull Microcopy failureWords(BorgHelper.@NonNull Outcome outcome) {
        String said = messagesOf(outcome.errors());
        String last = BorgHelper.lastLine(said);
        int exit = outcome.exitCode();
        for (String line : said.split("\n")) {
            if (line.startsWith(MISSING)) {
                return words("borg_backup_machine_state_missing").withArg("file",
                    Microcopy.literal(line.substring(MISSING.length()).strip()));
            }
        }
        if (exit == 73 || said.contains("Failed to create/acquire the lock")) {
            return words("borg_backup_busy");
        }
        if (exit == 80 || exit == 81 || said.contains("Connection closed by remote host")
                || said.contains("Broken pipe") || said.contains("Timeout, server")) {
            return words("borg_backup_connection").withArg("said", Microcopy.literal(last));
        }
        if (said.contains("storage quota") || said.contains("Quota exceeded")) {
            return words("borg_backup_full");
        }
        if (said.contains("No space left on device")) {
            return words("borg_backup_disk_full");
        }
        return words("borg_backup_failed_exit").withArg("code", String.valueOf(exit))
            .withArg("said", Microcopy.literal(last));
    }

    /** @return what Borg and ssh said, a JSON log line read for its message, every other line as it is */
    static @NonNull String messagesOf(@Nullable String errors) {
        if (errors == null || errors.isBlank()) {
            return "";
        }
        StringBuilder said = new StringBuilder();
        for (String line : errors.split("\n")) {
            String text = line.strip();
            if (text.isEmpty()) {
                continue;
            }
            if (text.startsWith("{")) {
                Map<String, Object> json = jsonLine(text);
                if ("archive_progress".equals(json.get("type")) || "progress_percent".equals(json.get("type"))
                        || "progress_message".equals(json.get("type"))) {
                    continue;
                }
                if (json.get("message") instanceof String message) {
                    text = message.strip();
                }
            }
            said.append(text).append('\n');
        }
        return said.toString();
    }

    private static @NonNull Map<String, Object> jsonLine(@NonNull String line) {
        try {
            return RawValues.map(new Dry().parse(line));
        } catch (RuntimeException unreadable) {
            return Map.of();
        }
    }

    static @Nullable Object parse(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return new Dry().parse(json);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    static @Nullable Instant instantOf(@Nullable Object text) {
        if (!(text instanceof String written) || written.isBlank()) {
            return null;
        }
        try {
            // Borg writes its times in UTC without a zone (2026-12-17T03:12:05.000000).
            return LocalDateTime.parse(written).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    static int number(@NonNull Map<String, Object> settings, @NonNull String name, int fallback) {
        return settings.get(name) instanceof Number number ? number.intValue() : fallback;
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }

    /** @return the servers whose Docker runs a backup's helper now, as the sending rows' journals name them */
    public static @NonNull Set<String> sendingServers() {
        Set<String> servers = new LinkedHashSet<>();
        for (Row row : Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).all()) {
            if (RawValues.map(RawValues.map(row.get(InstanceBackupModel.SUMMARY))
                    .get(InstanceBackupModel.SUMMARY_RUN)).get(SERVER) instanceof String server) {
                servers.add(server);
            }
        }
        return servers;
    }
}
