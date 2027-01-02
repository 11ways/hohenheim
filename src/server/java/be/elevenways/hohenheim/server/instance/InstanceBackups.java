package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.Retention;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.ReadableRecords;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.application.ReleaseComparison;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ImageIds;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupManifest.FileEntry;
import be.elevenways.hohenheim.server.backup.BackupManifest.InstanceProfile;
import be.elevenways.hohenheim.server.backup.BackupManifest.TemplateRef;
import be.elevenways.hohenheim.server.backup.BackupManifest.VariableEntry;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.UploadLedger;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.files.FileFailure;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.ImageIdentity;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.LandingCreateSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.OptionJudge;
import be.elevenways.zenit.common.edit.OptionRefusal;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageKinds;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Portable, encrypted instance exports to a configured backup target, and their
 * restore-to-a-NEW-instance path. Capture is cold (the snapshot mechanism's explicit
 * consistency model); the workload is redeployed BEFORE the upload so backup
 * downtime is the copy, not the transfer.
 *
 * The whole honesty budget lives here: a row goes COMPLETE only after the TARGET
 * confirmed the committed artifact's sha256; any failure removes the artifact and
 * leaves a FAILED row, and restore refuses everything but COMPLETE. A target that stopped
 * answering leaves it UNCHECKED, judged once it answers (settleSent). Restore-to-new
 * runs the FULL create story -- quota reservation via the ordinary save pipeline,
 * host admission, network policy, hardening, fenced deploy -- because a restore that
 * bypasses any of it is a hole.
 */
public final class InstanceBackups {

    private static final Retention.InstanceCaptures RETENTION = new Retention.InstanceCaptures(
            InstanceBackupModel.class,
        InstanceBackupModel.ID, InstanceBackupModel.INSTANCE_ID, InstanceBackupModel.STATUS,
        InstanceBackupModel.STATUS_COMPLETE, HohenheimSettings.Backup.RETENTION, "BACKUP");

    private final @NonNull InstanceService instances;
    private final @NonNull Function<Violations, RuntimeException> prerequisite;
    /** How a backup meets an operation that holds its app now (a deploy). */
    private final InstanceOperationLock.@NonNull Contention contention;

    public InstanceBackups() {
        this(new InstanceService());
    }

    InstanceBackups(@NonNull InstanceService instances) {
        this(instances, refused -> refused);
    }

    InstanceBackups(@NonNull InstanceService instances, @NonNull Function<Violations, RuntimeException> prerequisite) {
        this(instances, prerequisite, InstanceOperationLock.Contention.QUEUE);
    }

    InstanceBackups(@NonNull InstanceService instances, @NonNull Function<Violations, RuntimeException> prerequisite,
                    InstanceOperationLock.@NonNull Contention contention) {
        this.prerequisite = prerequisite;
        this.instances = instances;
        this.contention = contention;
    }

    /**
     * Capture, archive, encrypt, upload and VERIFY one backup of the instance to its
     * configured target (or an explicit override).
     *
     * @return the backup row id (status complete)
     * @throws Violations naming the refusal or failure
     */
    public int backupNow(int instanceId) {
        return backupNow(instanceId, true, BackupRun.SILENT);
    }

    /** {@link #backupNow(int)}, reporting its steps into a background run. */
    public int backupNow(int instanceId, @NonNull BackupRun run) {
        return backupNow(instanceId, true, run);
    }

    /** {@link #backupNow(int, boolean, BackupRun)} with no run to report into. */
    private int backupNow(int instanceId, boolean keepsFailed) {
        return backupNow(instanceId, keepsFailed, BackupRun.SILENT);
    }

    /**
     * {@link #backupNow(int)}.
     *
     * @param keepsFailed whether a failed capture leaves its failed row, the evidence a backup nobody waits on is read
     *                    by; a restore's fresh backup leaves none, its caller told why in its answer (R10 Q1)
     */
    private int backupNow(int instanceId, boolean keepsFailed, @NonNull BackupRun run) {
        // The capability gate BEFORE the target resolves: its violations name
        // the instance's backup-target configuration (and an SSH-era target adds the host's
        // admission state), which is operator information. Resolving first handed that
        // to any caller who could merely SEE the instance, against the uniform-refusal
        // doctrine requireOperationCapability documents. The explicit-target overload
        // asks again; the double ask is idempotent and keeps that entry gated too.
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.BACKUPS);
        Row row = requireRow(instanceId);
        Microcopy noTarget = backupRefusal(row);
        if (noTarget != null) {
            throw prerequisite(noTarget);
        }
        Target target = targetOf(row);
        if (target == null) {
            // Its default named a storage that is gone since the offer was judged: said by that name.
            String named = DatabaseBackups.configuredTargetName();
            throw prerequisite(named == null ? noTarget(row)
                : HohenheimMicrocopy.DATABASE.of("back_up_target_missing").withArg("target", named));
        }
        Row storage = Models.get(BackupTargetModel.class).findById(target.id());
        if (BorgBackups.isBorg(storage)) {
            return backupToRepository(instanceId, Objects.requireNonNull(storage), keepsFailed, run);
        }
        return backupNow(instanceId, target.id(), BackupStorages.forTarget(target.id()), keepsFailed, run);
    }

    /**
     * Where an instance's backups go: the storage it chose, else the installation's default storage
     * ({@link HohenheimSettings.Database#BACKUP_TARGET}, which database dumps follow too).
     *
     * @param id        the storage's record id
     * @param name      its name
     * @param byDefault whether it is the installation's default rather than the instance's own choice
     */
    public record Target(int id, @NonNull String name, boolean byDefault) {}

    /**
     * AIDEV-NOTE: the default is read at each backup, never copied onto the record: an app made before the default
     * was set follows it, and a changed default moves every app that chose none (R6: a new app was refused while the
     * installation had a default). A computer that chose none follows its owner app's own choice the same way, read
     * at each backup, before the default.
     *
     * @return where the instance's backups go now, null when it chose none and no default storage exists
     */
    public static @Nullable Target targetOf(@NonNull Row row) {
        Integer own = chosenTargetOf(row);
        Row target = DatabaseBackups.targetRowFor(own);
        return target == null ? null : new Target(target.get(BackupTargetModel.ID),
            String.valueOf((Object) target.get(BackupTargetModel.NAME)), own == null);
    }

    /**
     * Whether the instance has a storage to back up to, its own, its owner app's or the installation's default,
     * judged without a read but for a computer's owner, so a list's offers stay one query; the default's existence is
     * asked when a backup resolves it.
     */
    public static boolean hasTarget(@NonNull Row row) {
        return row.get(InstanceModel.BACKUP_TARGET_ID) != null || DatabaseBackups.configuredTargetName() != null
            || row.get(InstanceModel.OWNER_APP_ID) != null && chosenTargetOf(row) != null;
    }

    /** @return the storage the instance chose, else the one its owner app chose; null when neither chose one */
    private static @Nullable Integer chosenTargetOf(@NonNull Row row) {
        return chosenTargetOf(row, ownerId -> Models.get(InstanceModel.class).find().withTrashed()
            .where(InstanceModel.ID.eq(ownerId)).first());
    }

    /**
     * THE rule of where an instance's backups go before the installation's default: its own storage, else its owner
     * app's (a computer that chose none), the owner read withTrashed.
     */
    private static @Nullable Integer chosenTargetOf(@NonNull Row row,
                                                    @NonNull Function<Integer, @Nullable Row> ownerOf) {
        Integer own = row.get(InstanceModel.BACKUP_TARGET_ID);
        Integer ownerId = row.get(InstanceModel.OWNER_APP_ID);
        if (own != null || ownerId == null) {
            return own;
        }
        Row owner = ownerOf.apply(ownerId);
        return owner == null ? null : owner.get(InstanceModel.BACKUP_TARGET_ID);
    }

    /**
     * The live instances whose backups go to each of these storages by {@link #chosenTargetOf}: what a storage's
     * usage counts and names, in three reads whatever the count.
     *
     * @return the instances by the storage they back up to, in id order; a storage none chose is absent
     */
    public static @NonNull Map<Integer, List<Row>> choosing(@NonNull Collection<Integer> targetIds) {
        Map<Integer, List<Row>> chosen = new LinkedHashMap<>();
        if (targetIds.isEmpty()) {
            return chosen;
        }
        List<Row> candidates = new ArrayList<>(Models.get(InstanceModel.class).find()
            .where(InstanceModel.BACKUP_TARGET_ID.in(List.copyOf(targetIds))).all());
        List<Row> following = Models.get(InstanceModel.class).find().where(InstanceModel.OWNER_APP_ID.isNotNull())
            .and(InstanceModel.BACKUP_TARGET_ID.isNull()).all();
        Map<Integer, Row> owners = ownersOf(following);
        candidates.addAll(following);
        candidates.sort(Comparator.comparing(row -> (Integer) row.get(InstanceModel.ID)));
        for (Row candidate : candidates) {
            Integer target = chosenTargetOf(candidate, owners::get);
            if (target != null && targetIds.contains(target)) {
                chosen.computeIfAbsent(target, ignored -> new ArrayList<>()).add(candidate);
            }
        }
        return chosen;
    }

    /**
     * @return per instance id, the id of the storage its backups go to now ({@link #targetOf}), in at most two reads
     *         whatever the count; an instance going nowhere is absent; a chosen storage since
     *         removed keeps its id, where {@link #targetOf} answers null
     */
    public static @NonNull Map<Integer, Integer> targetIdsOf(@NonNull List<? extends Row> rows) {
        Map<Integer, Row> owners = ownersOf(rows);
        Map<Integer, Integer> targets = new HashMap<>();
        Integer fallback = null;
        boolean fallbackRead = false;
        for (Row row : rows) {
            Integer target = chosenTargetOf(row, owners::get);
            if (target == null) {
                if (!fallbackRead) {
                    Row byDefault = DatabaseBackups.targetRowFor(null);
                    fallback = byDefault == null ? null : byDefault.get(BackupTargetModel.ID);
                    fallbackRead = true;
                }
                target = fallback;
            }
            if (target != null) {
                targets.put(row.get(InstanceModel.ID), target);
            }
        }
        return targets;
    }

    /** @return the owner apps, read withTrashed, of those rows that chose no storage but follow an owner, by id */
    private static @NonNull Map<Integer, Row> ownersOf(@NonNull List<? extends Row> rows) {
        Set<Integer> ownerIds = new HashSet<>();
        for (Row row : rows) {
            if (row.get(InstanceModel.BACKUP_TARGET_ID) == null && row.get(InstanceModel.OWNER_APP_ID) != null) {
                ownerIds.add(row.get(InstanceModel.OWNER_APP_ID));
            }
        }
        Map<Integer, Row> owners = new HashMap<>();
        if (ownerIds.isEmpty()) {
            return owners;
        }
        for (Row owner : Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.ID.in(List.copyOf(ownerIds))).all()) {
            owners.put(owner.get(InstanceModel.ID), owner);
        }
        return owners;
    }

    /** @return the refusal of an instance with no storage of its own and no installation default */
    private static @NonNull Microcopy noTarget(@NonNull Row row) {
        return HohenheimMicrocopy.VIOLATIONS.of("instance_backup_target_none")
            .withArg("name", String.valueOf((Object) row.get(InstanceModel.NAME)));
    }

    /**
     * Why the instance cannot be backed up at all, or null when it can: THE rule behind the refusal of
     * {@link #backupNow} and the reason its offer is disabled.
     *
     * AIDEV-NOTE: an application built from git or a build context is refused (decided round R3g): its backup lane
     * restores a serving release from the captured artifact, and such an application's artifact is a build of a
     * commit nothing here can reproduce. Backing up only its data volumes would be a new payload, not decided.
     */
    public static @Nullable Microcopy backupRefusal(@NonNull Row row) {
        Microcopy moving = MoveWork.refusal(row);
        if (moving != null) {
            return moving;
        }
        Microcopy source = sourceRefusal(row);
        if (source != null) {
            return source;
        }
        return hasTarget(row) ? null : noTarget(row);
    }

    /**
     * The part of {@link #backupRefusal} no later setting lifts, so a schedule's back up step on it is refused at save.
     *
     * @return the refusal, null for a source a backup can restore
     */
    public static @Nullable Microcopy sourceRefusal(@NonNull Row row) {
        return sourceUnreproducible(row) ? HohenheimMicrocopy.VIOLATIONS.of("instance_backup_source_unreproducible")
            .withArg("name", String.valueOf((Object) row.get(InstanceModel.NAME))) : null;
    }

    /** Whether the record is an application whose release is built from git or a build context. */
    private static boolean sourceUnreproducible(@NonNull Row row) {
        Map<String, Object> settings = RawValues.map(row.get(InstanceModel.SETTINGS));
        return InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))
            && (SiteSources.hasRepository(settings) || settings.containsKey("build_context"));
    }

    /**
     * Why an app cannot be carried to another server by its capture, said before the move stops anything: a
     * release-managed app that never served has no release to carry, and an app whose backup is being sent cannot be
     * deleted here once it landed there.
     *
     * @return the refusal, null when its capture can carry it
     */
    public static @Nullable Microcopy moveRefusal(@NonNull Row row) {
        if (InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))
                && ApplicationReleases.ownedServing(row.get(InstanceModel.ID)) == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("application_never_built")
                .withArg("name", String.valueOf((Object) row.get(InstanceModel.NAME)));
        }
        Microcopy bound = WriteOnceFolders.moveRefusal(row);
        return bound != null ? bound : sendingRefusal(row, "backup_sending_move");
    }

    /**
     * THE refusal of a change that would take away what a backup still reads: an app, its folders and their copies stay
     * where they are until its backup was sent and read back, to whichever storage it goes.
     *
     * @param words the refusal's key, naming the app as {@code name}
     * @return the refusal, null while no backup of the app is being made or sent
     */
    static @Nullable Microcopy sendingRefusal(@NonNull Row app, @NonNull String words) {
        int appId = app.get(InstanceModel.ID);
        return BackupTurn.anyHeld(List.of(appId)) || BorgBackups.sending(appId)
            ? HohenheimMicrocopy.VIOLATIONS.of(words).withArg("name",
                String.valueOf((Object) app.get(InstanceModel.NAME))) : null;
    }

    /**
     * Explicit-target variant (tests, future re-target flows).
     *
     * AIDEV-NOTE: the backup's activity row is written HERE, once, whichever surface asked (the API, the admin, a
     * schedule step); no surface writes one of its own. A failed attempt writes one too, carrying the failure's own
     * reason: a scheduled backup that fails has no toast, so the log is where an operator reads why. A REFUSAL writes
     * none: what refuses in words before the capture began (no room, an unusable storage, the app busy) changed
     * nothing, and its caller is told (found 2026-11-30: a refused back_up left "You backed up" in the history).
     */
    public int backupNow(int instanceId, @Nullable Integer targetId, @NonNull StorageAdapter target) {
        return backupNow(instanceId, targetId, target, true, BackupRun.SILENT);
    }

    private int backupNow(int instanceId, @Nullable Integer targetId, @NonNull StorageAdapter target,
                          boolean keepsFailed, @NonNull BackupRun run) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.BACKUPS);
        Row owner = requireRow(instanceId);
        Attempt attempt = new Attempt(keepsFailed);
        attempt.run = run;
        int backupId = recorded(instanceId, attempt, () -> captured(instanceId, owner, targetId, target, attempt));
        // The count the storage keeps ran once the claim was let go (pruneForRetention).
        run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_file_kept"));
        Row made = Models.get(InstanceBackupModel.class).findById(backupId);
        if (made != null) {
            run.outcome(doneOutcome(made, String.valueOf((Object) owner.get(InstanceModel.NAME)), run.took()));
        }
        // Its storage took this backup: an upload an earlier process left there while it was closed is settled now.
        if (targetId != null) {
            LEDGER.settleOpened(targetId, target);
        }
        return backupId;
    }

    /**
     * A backup of the app to a Borg repository (design BG0 module 2): its turn of the repository first, the
     * repository asked, the app's folders held at one instant under its claim, then sent once the claim is let go.
     *
     * AIDEV-NOTE: the order is the design's: the repository's turn is waited for without a deadline and BEFORE the
     * app is touched, so a snapshot is taken only once it can be sent; a repository that does not answer refuses
     * before anything is held or stopped and leaves no row (FO144 4c).
     *
     * AIDEV-NOTE: the turn and the app's claim are never waited for while the other is held, so neither a deadlock
     * nor a repository kept from every other app's backup by ONE app's deploy (BG2c, found 2026-12-17: a nightly
     * backup queued for an hour-long deploy inside the turn). Holding the turn, the claim is only TAKEN when free
     * (runIfIdle); when an operation holds it, the turn is given back, the operation is waited for holding nothing
     * (an empty claim), and the turn is queued for again; no new wait starts once the time this backup may wait
     * ({@link #contention}) passed since the first, which then refuses as such a claim gives
     * up. A caller that holds the app's claim itself (its own operation, as a restore's fresh backup first) captures
     * re-entrant and so waits for the turn holding that claim: its own operation already holds the app.
     */
    private int backupToRepository(int instanceId, @NonNull Row storage, boolean keepsFailed,
                                   @NonNull BackupRun run) {
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.BACKUPS);
        Row owner = requireRow(instanceId);
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, BorgBackups.serverOf(owner));
        // The app's server without Borg's image (another than the one the storage was tested from) is prepared as the
        // run's first step, said in its line, before the repository's turn is asked or the app is held.
        try {
            BorgImage.prepareInRun(repository.serverName(), run::progress);
        } catch (IOException notPrepared) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_backup_not_started")
                .withArg("server", repository.serverName()).withArg("reason", String.valueOf(notPrepared.getMessage())));
        }
        Attempt attempt = new Attempt(keepsFailed);
        attempt.repository = repository;
        attempt.run = run;
        InstanceOperationLock claims = this.instances.operations();
        Now.Deadline giveUp = Now.deadline(Duration.ofSeconds(this.contention.waitSeconds()));
        WindDown windDown = new WindDown(instanceId, owner, run);
        return recorded(instanceId, attempt, () -> {
            while (true) {
                if (!claims.heldHere(instanceId)) {
                    windDown.await();
                }
                Integer sent = BorgRuns.writing(repository.address(),
                    readers -> run.progress(BorgRuns.waitsFor(readers)), () -> {
                    BorgBackups.settleStuck(repository);
                    BorgBackups.requireAnswers(repository, owner);
                    if (claims.heldHere(instanceId)) {
                        captured(instanceId, owner, repository.storageId(), null, attempt);
                    } else {
                        boolean[] captured = new boolean[1];
                        boolean idle = claims.runIfIdle(instanceId, () -> {
                            if (!windDown.lasts() && attempt.takesTurn(instanceId)) {
                                capture(instanceId, owner, repository.storageId(), null, attempt);
                                captured[0] = true;
                            }
                        });
                        if (!idle || !captured[0]) {
                            return null;
                        }
                    }
                    if (attempt.sent != null) {
                        // Sent inside the claim, its app stopped for its Docker volumes: nothing is left to send.
                        return attempt.sent;
                    }
                    // The claim is let go: a deploy may run while the copies are sent.
                    return BorgBackups.send(Objects.requireNonNull(attempt.borg, "the capture handed its copies"),
                        run, keepsFailed);
                });
                if (sent != null) {
                    return sent;
                }
                if (giveUp.passed()) {
                    throw HohenheimViolations.instanceRefusal("instance_operation_in_progress", requireRow(instanceId),
                        null);
                }
                // The app is busy (a deploy, or its former version winding down): waited for with the turn given
                // back, so other apps' backups go on.
                claims.exclusive(instanceId, this.contention, () -> { });
                BackupTurn.await(owner, giveUp.remaining());
            }
        });
    }

    /**
     * Runs a backup's capture holding the app's claim, waiting for an operation that holds it now (a deploy) as long
     * as this backup may ({@link #contention}).
     *
     * AIDEV-NOTE: QUEUED unless its caller waits for the answer, since a backup's command is no longer the app's claim
     * (InstanceOperations.BACKUP_COMMAND): a schedule's backup that meets a deploy waits for it, as it did while the
     * command's lease waited for that claim, never refused. The HTTP API's was refused after that lease's half minute
     * and queued for an hour from 2026-12-17 to 2026-12-24, its caller long gone. An application's serving release must
     * moreover be the one a finished converge left.
     *
     * AIDEV-NOTE: a backup to a file storage holds the app for its capture alone too (2026-12-31: an app of 37 GB
     * refused every command, change and release for the 29 minutes its archive was sent and read back). What it sends
     * is read from copies held at that instant and from its work folder, and everything its manifest says of the app
     * was read under the claim ({@link Sending}). From its capture on it holds the app's backup turn
     * ({@link BackupTurn}), which keeps a second backup, and every removal of the app, away from it.
     *
     * @return the backup's row id
     */
    private int captured(int instanceId, @NonNull Row owner, @Nullable Integer targetId,
                         @Nullable StorageAdapter target, @NonNull Attempt attempt) {
        InstanceOperationLock claims = this.instances.operations();
        if (claims.heldHere(instanceId)) {
            // Its caller's own operation holds the app, so a drain waits for that one: the capture refuses it in words.
            int made = claims.exclusive(instanceId, this.contention, () -> {
                if (!attempt.takesTurn(instanceId)) {
                    throw BackupTurn.busy(owner);
                }
                return capture(instanceId, owner, targetId, target, attempt);
            });
            return attempt.sending == null ? made : send(attempt.sending, attempt);
        }
        WindDown windDown = new WindDown(instanceId, owner, attempt.run);
        Now.Deadline giveUp = Now.deadline(Duration.ofSeconds(this.contention.waitSeconds()));
        while (true) {
            windDown.await();
            // Waited for holding nothing: whoever holds the app meanwhile may take a backup of its own first.
            BackupTurn.await(owner, giveUp.remaining());
            // A deploy it queued behind leaves a drain of its own: the claim is let go for it, and it is waited for.
            Integer made;
            try {
                made = claims.exclusive(instanceId, this.contention, () -> windDown.lasts()
                    || !attempt.takesTurn(instanceId) ? null : capture(instanceId, owner, targetId, target, attempt));
            } catch (RuntimeException failed) {
                // The claim's own end can fail after the capture: nothing reads the held copies any more.
                abandon(attempt);
                throw failed;
            }
            if (made != null) {
                // The claim is let go: the app is released, stopped, changed and asked while its archive is sent.
                return attempt.sending == null ? made : send(attempt.sending, attempt);
            }
        }
    }

    /**
     * What a backup of an application waits for before it takes the app: the version a deploy or a roll back just
     * replaced, which runs on until its last requests ended (ReleaseEngine's drain).
     *
     * AIDEV-NOTE: waited for holding NOTHING, since the drain queues for the app's own claim. All of one backup's
     * waits together last no longer than one drain may take, and than its caller waits for an answer
     * ({@link #contention}): backups of several apps one after another never hold a schedule's worker longer than that
     * each, however many deploys follow each other meanwhile.
     */
    private final class WindDown {

        private final int instanceId;
        private final @NonNull Row owner;
        private final @NonNull BackupRun run;
        private final boolean releases;
        /** What is left of the time this backup may wait, null before its first wait. */
        private @Nullable Duration left;

        private WindDown(int instanceId, @NonNull Row owner, @NonNull BackupRun run) {
            this.instanceId = instanceId;
            this.owner = owner;
            this.run = run;
            this.releases = InstanceKinds.isReleaseManaged(owner.get(InstanceModel.KIND));
        }

        /** @return whether the app's former version still winds down */
        private boolean lasts() {
            return this.releases && ReleaseEngine.windingDown(this.instanceId) != null;
        }

        /**
         * Waits until none does, saying so in the run; nothing at all for an app of which none does.
         *
         * @throws Violations {@code instance_backup_winding_down} when one still does at the end of that time
         */
        private void await() {
            Row former = this.releases ? ReleaseEngine.windingDown(this.instanceId) : null;
            if (former == null) {
                return;
            }
            if (this.left == null) {
                Duration drain = ReleaseEngine.drainAtMost(this.instanceId, former);
                Duration answer = Duration.ofSeconds(InstanceBackups.this.contention.waitSeconds());
                this.left = drain.compareTo(answer) < 0 ? drain : answer;
            }
            this.run.progress(HohenheimMicrocopy.INSTANCE.of("back_up_waits_wind_down")
                .withArg("app", InstanceModel.nameOf(this.owner)));
            Now.Stopwatch waited = Now.stopwatch();
            if (this.left.isNegative() || !ReleaseEngine.awaitWindDown(this.instanceId, this.left)) {
                throw windsDown(this.owner);
            }
            this.left = this.left.minusNanos(waited.elapsedNanos());
        }
    }

    /** The refusal of a backup while the app's former version winds down. */
    private static @NonNull Violations windsDown(@NonNull Row owner) {
        return HohenheimViolations.instanceRefusal("instance_backup_winding_down", owner, null);
    }

    /** The capture of a backup by the app's kind; the caller holds the app's claim. */
    private int capture(int instanceId, @NonNull Row owner, @Nullable Integer targetId,
                        @Nullable StorageAdapter target, @NonNull Attempt attempt) {
        return InstanceKinds.isReleaseManaged(owner.get(InstanceModel.KIND))
            ? backupApplication(instanceId, targetId, target, attempt)
            : backupResolved(instanceId, targetId, target, requireRow(instanceId),
                this.instances.resolve(instanceId), false, attempt);
    }

    /**
     * Runs one backup and records it on the app: a backup's activity line, or its failure's with the failure's own
     * reason; a refusal before the capture began writes none.
     */
    private int recorded(int instanceId, @NonNull Attempt attempt, @NonNull Supplier<Integer> backup) {
        int backupId;
        try {
            backupId = backup.get();
        } catch (RuntimeException failed) {
            if (OperationRuns.stoppedBy(failed)) {
                // A person's stop ended it before anything was kept: said as such, never as a failure.
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.BACKUP_STOPPED));
            } else if (failed instanceof DomainRefusal unknown && unknown.is(ZenitRefusalReason.OUTCOME_UNKNOWN)) {
                // Whether it ended is not known: neither a failure nor a stop is said until it is.
                Blast.log("BACKUP: the backup of instance", instanceId, "ended unknown -", unknown.getMessage());
            } else if (attempt.began || !(failed instanceof Violations || failed instanceof DomainRefusal)) {
                // Kept as words, each reader reading them in their own language; raw text only redacted, as a literal.
                Blast.log("BACKUP: the backup of instance", instanceId, "failed -",
                    ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, instanceId, failed));
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.BACKUP_FAILED, Map.of(HohenheimActivityAction.REASON_KEY,
                        ConsoleRedaction.storedLine(HohenheimViolations.wordsOf(failed),
                            ConsoleRedaction.secretsOf(instanceId), DeployFailure.UNKNOWN.said(Map.of())))));
            }
            throw failed;
        } finally {
            attempt.endTurn();
        }
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(HohenheimActivityAction.BACKUP, Map.of(HohenheimActivityAction.BACKUP_KEY, backupId)));
        return backupId;
    }

    /** The application lane of {@link #backupNow}; the caller holds the application's lock. */
    private int backupApplication(int instanceId, @Nullable Integer targetId,
                                  @Nullable StorageAdapter target, @NonNull Attempt attempt) {
        Row owner = requireRow(instanceId);
        // A move carries the serving release's image instead (captureApplication); a backup cannot restore it.
        if (attempt.move == null && sourceUnreproducible(owner)) {
            throw Violations.ofForm(Objects.requireNonNull(backupRefusal(owner)));
        }
        // Only the app's own holder gets here while one does (captured): it cannot wait for a drain that waits for it.
        if (ReleaseEngine.windingDown(instanceId) != null) {
            throw windsDown(owner);
        }
        Row serving = ApplicationReleases.ownedServing(instanceId);
        if (serving == null) {
            throw HohenheimViolations.instanceRefusal("instance_backup_failed", owner,
                new IOException("Application has no serving release to capture"));
        }
        int[] result = new int[1];
        ApplicationReleases.inScopeUnchecked(instanceId, () -> result[0] =
            backupResolved(instanceId, targetId, target, owner,
                this.instances.resolve(serving.get(InstanceModel.ID)), true, attempt));
        return result[0];
    }

    /**
     * One backup's attempt: whether its capture began (a throw before it is a refusal, one after it a failed backup),
     * and whether a failure leaves a failed row ({@link #backupNow(int, boolean)}).
     */
    private static final class Attempt {

        private final boolean keepsFailed;
        private boolean began;
        /** Where a move's capture goes instead of a backup target, null for a backup. */
        private @Nullable MovedArchive move;
        /** The Borg backup's held copies, handed to its sending; null until held. */
        private InstanceVolumes.@Nullable Held held;
        /** When its kept folders were held, for the run's first line; null until then. */
        private @Nullable Instant heldAt;
        /** The Borg repository the backup goes to, null for a storage that keeps it as one file. */
        private BorgBackups.@Nullable Repository repository;
        /** The Borg backup's row and journal, written before anything was held. */
        private BorgBackups.@Nullable Begun begun;
        /** What the capture hands to the Borg sending once the claim is let go. */
        private BorgBackups.@Nullable Capture borg;
        /**
         * The Borg backup's row id once sent INSIDE the claim, its app stood stopped for its Docker volumes; null when
         * the sending follows the claim.
         */
        private @Nullable Integer sent;
        /** Where its steps are reported. */
        private @NonNull BackupRun run = BackupRun.SILENT;
        /** What a file storage's backup sends once the claim is let go, null for every other lane. */
        private @Nullable Sending sending;
        /** The app's backup turn, held from its capture until the backup ended. */
        private @Nullable Lease turn;

        private Attempt(boolean keepsFailed) {
            this.keepsFailed = keepsFailed;
        }

        /** @return whether this backup has the app's backup turn now; asked while the app's claim is held */
        private boolean takesTurn(int instanceId) {
            if (this.turn == null) {
                this.turn = BackupTurn.take(instanceId);
            }
            return this.turn != null;
        }

        private void endTurn() {
            Lease held = this.turn;
            this.turn = null;
            if (held != null) {
                held.release();
            }
        }
    }

    /** What a move does with an app's captured manifest and payload files, instead of storing them as a backup. */
    @FunctionalInterface
    public interface MovedArchive {

        /** Writes the files somewhere of the move's own: they are deleted once this returns. */
        void write(@NonNull BackupManifest manifest, @NonNull Map<String, Path> files) throws IOException;
    }

    /**
     * Captures the app as a backup does, every lane and payload of it, and hands what it captured to {@code archive}
     * instead of storing a backup: no backup row, no storage, nothing kept.
     *
     * AIDEV-NOTE: the one capture of an app's data, shared with the backup so a move carries exactly what a restore
     * restores (wave X1, 2026-12-04). The move stopped the app before; a lane that would pause or stop it finds it
     * stopped and leaves it so. The caller holds the app's claim, which is re-entrant on its thread.
     *
     * @throws Violations naming the refusal or the failure, in the backup's own words
     */
    public void captureForMove(int instanceId, @NonNull MovedArchive archive) {
        Row owner = requireRow(instanceId);
        Microcopy bound = WriteOnceFolders.moveRefusal(owner);
        if (bound != null) {
            throw Violations.ofForm(bound);
        }
        Attempt attempt = new Attempt(false);
        attempt.move = archive;
        if (InstanceKinds.isReleaseManaged(owner.get(InstanceModel.KIND))) {
            this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.QUEUE,
                () -> backupApplication(instanceId, null, null, attempt));
        } else {
            this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
                () -> backupResolved(instanceId, null, null, owner, this.instances.resolve(instanceId), false,
                    attempt));
        }
    }

    /**
     * The rule a Borg repository refuses an app's backups by (FO144 6), as the judge of the storages the app's form
     * offers: the capture's own facts, read once per form and only once a Borg storage is judged. Facts it could not
     * read (the app's server not reached) leave a Borg storage unjudged, in the words of what failed.
     *
     * @return the judge, null for a form editing no app
     */
    public static @Nullable OptionJudge borgJudge(@NonNull EditContext context) {
        if (!(context.record() instanceof Row app) || app.get(InstanceModel.ID) == null) {
            return null;
        }
        InstanceBackups backups = new InstanceBackups();
        Supplier<OptionRefusal> verdict = new Supplier<>() {
            private boolean read;
            private @Nullable OptionRefusal held;

            @Override
            public @Nullable OptionRefusal get() {
                if (!this.read) {
                    this.held = backups.borgVerdict(app);
                    this.read = true;
                }
                return this.held;
            }
        };
        return storage -> BorgBackups.isBorg(storage) ? verdict.get() : null;
    }

    /** @return why a Borg repository refuses the app's backups, as {@link #capture} would find it; null when none */
    private @Nullable OptionRefusal borgVerdict(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        try {
            boolean application = InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND));
            Resolved resolved;
            if (application) {
                Row serving = ApplicationReleases.ownedServing(appId);
                if (serving == null) {
                    return OptionRefusal.unjudged(HohenheimMicrocopy.VIOLATIONS.of("borg_pick_no_release")
                        .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
                }
                Resolved[] held = new Resolved[1];
                ApplicationReleases.inScopeUnchecked(appId,
                    () -> held[0] = this.instances.resolve(serving.get(InstanceModel.ID)));
                resolved = held[0];
            } else {
                resolved = this.instances.resolve(appId);
            }
            NativeSnapshotSupport guest = resolved.runtime() instanceof NativeSnapshotSupport held ? held : null;
            Microcopy refused = BorgBackups.captureRefusal(app, guest == null ? null
                : guest.guestFacts(resolved.spec()));
            return refused == null ? null : OptionRefusal.refused(refused);
        } catch (IOException | Violations | DomainRefusal unread) {
            // AIDEV-NOTE: the words name the app alone: what failed is the server's, which an editor of the app may
            // not read (its address, its errors), so it is never said here; the save checks the storage again.
            return OptionRefusal.unjudged(HohenheimMicrocopy.VIOLATIONS.of("borg_pick_unjudged")
                .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
        }
    }

    /** @return the volumes a capture archives through the daemon: none for an application or a whole machine */
    private static @NonNull Map<String, String> captureVolumes(@NonNull Resolved resolved, boolean application,
                                                               boolean wholeMachine) {
        return application || wholeMachine ? Map.of() : InstanceSnapshots.logicalVolumes(resolved);
    }

    private int backupResolved(int instanceId, @Nullable Integer targetId,
                               @Nullable StorageAdapter target, Row owner, Resolved resolved,
                               boolean application, @NonNull Attempt attempt) {
        int runtimeId = resolved.row().get(InstanceModel.ID);
        InstanceOperationGuard.requireOperable(owner);
        InstanceOperationGuard.requireOperable(resolved.row());
        // Before anything is held still or stopped: an empty folder is never taken for the app's data.
        AreaData.requireReadable(instanceId);
        NativeSnapshotSupport nativeSupport = resolved.runtime()
            instanceof NativeSnapshotSupport n ? n : null;
        VolumeSnapshotSupport support = nativeSupport == null
            ? InstanceSnapshots.requireSupport(resolved) : null;
        // An application's kept folders are held at an instant and archived on its server as every host volume is
        // (below): the daemon reads none of them, so its stop lasts the instant, not the copy.
        Map<String, String> volumes = captureVolumes(resolved, application, nativeSupport != null);
        // Usable BEFORE the capture: a dead storage must not cost the workload downtime. A move stores nothing there;
        // a Borg repository was asked in its turn, and refuses here what is no folder it can hold.
        // A guest's own facts (its kind, its pool's driver), read once: what a repository refuses it by, and what its
        // manifest says of it.
        NativeSnapshotSupport.GuestFacts guestFacts = null;
        if (attempt.repository != null) {
            if (nativeSupport != null) {
                try {
                    guestFacts = nativeSupport.guestFacts(resolved.spec());
                } catch (IOException unread) {
                    throw HohenheimViolations.instanceRefusal("instance_backup_failed", owner, unread);
                }
            }
            Microcopy refused = WriteOnceFolders.refusal(owner, "volume_write_once_borg");
            if (refused == null) {
                refused = BorgBackups.captureRefusal(owner, guestFacts);
            }
            if (refused != null) {
                throw Violations.ofForm(refused);
            }
        } else if (attempt.move == null) {
            try {
                BackupStorages.requireUsable(Objects.requireNonNull(target, "a backup's target"));
            } catch (IOException unhealthy) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_unhealthy")
                    .withArg("reason", unhealthy instanceof BackupStorages.Failure storage
                        ? storage.words() : BackupStorages.unavailable()));
            }
        }
        // Where its work lies (a guest's export and disks): beside its storage on that storage's area, refused here
        // while that area is away, else staging_path; a move and a Borg repository stage in staging_path.
        Path work = attempt.move == null && attempt.repository == null ? workRoot(targetId) : stagingRoot();
        InstanceStatus live = resolved.liveStatus();
        InstanceSnapshots.requirePresent(live, resolved);
        boolean wasRunning = live.running();
        ReleaseEngine.SourceIdentity served = application ? requireCoherentApplication(owner, resolved) : null;
        if (application) {
            requireOneVersionRuns(owner, resolved);
        }
        // A folder at its size limit cannot take the save its game's pause waits for: refused before anything pauses,
        // stops or is written, its words naming the folder (R10 Q1), never a wait that ran out.
        SnapshotInstant.requireSavable(owner, SnapshotInstant.pauseFor(resolved.handler(), owner, wasRunning,
            nativeSupport == null && !volumes.isEmpty(), InstanceVolumes.keepsAny(instanceId)));

        // The folders the app owns ride its backup, read from snapshots while its computers run: this one indexed read
        // is all a backup of an app owning none pays (SharedFolderModel.findOwnedBy).
        List<Row> ownedFolders = Models.get(SharedFolderModel.class).findOwnedBy(List.of(instanceId));
        String stamp = UtcStamp.now();
        Path staging = work.resolve(BACKUP_STAGING_PREFIX + instanceId + "-" + stamp);
        // Where the archive is written: in place on a folder storage of this machine, where it stays, else nowhere
        // here: every other storage takes it as it is written (BackupStorages.storeWriting). A move and a Borg
        // repository write none.
        Path inPlace = attempt.move == null && attempt.repository == null ? inPlaceFolder(targetId) : null;
        boolean moves = attempt.move != null;
        // Judged BEFORE anything stops: a staging disk without room for what lands on it (its data counted while the
        // workload still runs) must not cost the workload downtime, nor leave a row for a backup that wrote nothing.
        // A Borg repository reads the held copies where they lie: nothing is staged but the manifest and the program
        // file, so neither the staging disk's room nor a cap is asked (design BG0 2c); nor is it for a backup of
        // folders alone, which stages nothing whether it is written in place or sent as it is written.
        Counted counted = attempt.repository != null ? null
            : measuredData(instanceId, resolved, support, nativeSupport, volumes, ownedFolders);
        boolean stages = moves || nativeSupport != null || !volumes.isEmpty() || application;
        long cap = attempt.repository != null || !stages ? Long.MAX_VALUE
            : captureCap(owner, work, inPlace, counted, moves);
        // What this backup needs beside what is free, kept on its row: how an app outgrowing a disk is seen coming.
        Map<String, Object> room = new LinkedHashMap<>();
        if (stages && counted != null && attempt.move == null && attempt.repository == null) {
            BackupRoom.note(room, BackupRoom.WORK, stagingRoom(counted, liesBeside(work, inPlace)),
                freeOrNull(work));
        }
        // The storage's own room, judged as well before anything stops: a storage on a drive too small for the backup
        // (a storage area's, say) costs the workload no downtime and leaves no row. A move stores nothing there. What
        // it has past its reserve bounds each folder read into the archive: never the work folder's room, which no
        // folder passes through (2026-12-30: 47.7 GB refused at half of what a disk it never touched had free).
        long streamCap = cap;
        if (attempt.move == null && attempt.repository == null) {
            streamCap = requireTargetRoom(owner, targetId, Objects.requireNonNull(target, "a backup's target"),
                counted == null ? null : counted.total());
            if (counted != null && streamCap != Long.MAX_VALUE) {
                long reserve = DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
                BackupRoom.note(room, BackupRoom.STORAGE, Math.addExact(counted.total(), reserve),
                    Math.addExact(streamCap, reserve));
            }
        }
        if (nativeSupport != null && attempt.repository == null) {
            // The daemon's backups store holds each object of the export in turn: judged once, its warning told once.
            Microcopy slower;
            try {
                slower = nativeSupport.judgeExportRoom(resolved.spec(), exportSubject(owner));
            } catch (IOException unjudged) {
                throw HohenheimViolations.instanceRefusal("instance_backup_failed", owner, unjudged);
            }
            if (slower != null) {
                OperationTold.tell(slower);
            }
        }
        // The backup's duration starts here, its capture next; every row it writes keeps it, failed ones too.
        Instant started = Now.instant();
        attempt.began = true;
        if (attempt.repository != null) {
            // Its row, its archive's name and the place of every copy are written before anything is held.
            attempt.begun = BorgBackups.begin(attempt.repository, instanceId, ownedFolders, started,
                nativeSupport != null);
        }
        BackupManifest.ApplicationEntry applicationEntry = null;
        ImageIdentity applicationImage = null;
        Map<String, Path> applicationFiles = new LinkedHashMap<>();
        if (application) {
            try {
                Files.createDirectories(staging);
                applicationImage = InstanceSnapshots.requireSupport(resolved).imageIdentity(resolved.spec());
                applicationEntry = captureApplication(owner, resolved, Objects.requireNonNull(served), applicationImage,
                    staging, applicationFiles);
            } catch (IOException | RuntimeException error) {
                Blast.log("BACKUP: the program of application", instanceId, "could not be captured -",
                    ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, instanceId, error));
                throw captureFailed(attempt, instanceId, targetId, started, owner, staging, error);
            }
        }

        // What the capture produced, filled in by the window's work.
        List<List<VolumeSnapshotSupport.CapturedVolume>> capturedHolder = new ArrayList<>(1);
        List<ImageIdentity> imageHolder = new ArrayList<>(1);
        List<NativeSnapshotSupport.ExportedDisk> disks = new ArrayList<>();
        // AIDEV-NOTE: the declared host-directory volumes ride every backup, an application's kept folders among
        // them (RB1, 2026-12-17: they were read through the daemon while the app stood stopped, a minute of 2.9 GB),
        // read on the host's volume storage from the snapshots of one instant.
        List<InstanceVolumes.Archived> hostVolumes = new ArrayList<>();
        // The volume lane's declared host volumes held for a backup, read straight into its archive; null otherwise.
        InstanceVolumes.Held streamedVolumes = null;
        String serverName = HostModel.nameOf(resolved.serverId());
        // How the app was held still for its folders' snapshot, said by the backup's read; null when nothing was.
        SnapshotInstant.Taken taken;
        String payload;
        // Where a guest held whole for a repository lies on its server; null for every other capture.
        NativeSnapshotSupport.BackupHold guestHold = null;
        if (nativeSupport != null && attempt.begun != null) {
            // -- capture phase (a guest held whole for a repository) -------------
            // AIDEV-NOTE: BG8 2a: no export is made or staged. The guest and its data disks are held as a snapshot
            // of their own, named by the row (journaled by begin before it is taken), which the helper binds read only
            // once the claim is let go; its kept folders are held at their own instant first, as the export's are.
            // Holds an earlier run left (killed, or not released) are removed first, each by its row's state.
            String prior = wasRunning ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED;
            payload = BackupManifest.PAYLOAD_BORG_GUEST;
            SnapshotInstant.Taken[] instant = new SnapshotInstant.Taken[1];
            attempt.held = heldAtInstant(attempt, instanceId, owner, resolved, wasRunning, serverName, instant,
                targetId, started);
            taken = instant[0];
            String holdName = Objects.requireNonNull(attempt.begun.guestHold(), "a guest's hold was named");
            NativeSnapshotSupport.BackupHold[] holding = new NativeSnapshotSupport.BackupHold[1];
            try {
                sweepGuestHolds(nativeSupport, resolved.spec());
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, false,
                        prior, false, InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        imageHolder.add(nativeSupport.imageIdentity(resolved.spec()));
                        holding[0] = nativeSupport.holdForBackup(resolved.spec(), holdName);
                    });
            } catch (IOException | RuntimeException error) {
                failedRow(attempt, instanceId, targetId, started, null,
                    stored(captureWords(resolved.row(), error, work)));
                if (error instanceof Violations refused) {
                    throw refused;
                }
                Violations failed = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                    "instance_backup_failed", resolved.row(), null).withArg("reason", captureWords(resolved.row(),
                    error, work)));
                failed.initCause(error);
                throw failed;
            }
            guestHold = holding[0];
        } else if (nativeSupport != null) {
            // -- capture phase (native lane: LIVE, crash-consistent) ------------
            // The daemon's own atomic export stands in for the stop; the CAPTURING
            // stamp still gates rival power actions for the operation's duration, and a
            // capture changes no data, so a failed one hands the record back as it was.
            // Its declared host volumes are held at their own instant first (heldAtInstant), as every lane's are.
            String prior = wasRunning ? InstanceModel.STATUS_RUNNING
                : InstanceModel.STATUS_STOPPED;
            payload = BackupManifest.PAYLOAD_INSTANCE_EXPORT;
            SnapshotInstant.Taken[] instant = new SnapshotInstant.Taken[1];
            InstanceVolumes.Held held = heldAtInstant(attempt, instanceId, owner, resolved, wasRunning, serverName,
                instant, targetId, started);
            taken = instant[0];
            try (InstanceVolumes.Held snapshots = held) {
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, false,
                        prior, false, InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        Files.createDirectories(staging);
                        imageHolder.add(nativeSupport.imageIdentity(resolved.spec()));
                        Path export = staging.resolve("instance.tar");
                        long size = nativeSupport.exportBackup(resolved.spec(), export,
                            cap, false);
                        capturedHolder.add(List.of(new VolumeSnapshotSupport.CapturedVolume(
                            "instance", "/", export, size)));
                        disks.addAll(nativeSupport.exportDisks(resolved.spec(), staging,
                            cap));
                        hostVolumes.addAll(snapshots.archive(staging, cap));
                    });
            } catch (IOException | RuntimeException error) {
                FileTrees.deleteQuietly(staging);
                failedRow(attempt, instanceId, targetId, started, null,
                    stored(captureWords(resolved.row(), error, work)));
                if (error instanceof Violations refused) {
                    throw refused;
                }
                Violations failed = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                    "instance_backup_failed", resolved.row(), null).withArg("reason", captureWords(resolved.row(),
                    error, work)));
                failed.initCause(error);
                throw failed;
            }
        } else {
            // -- capture phase (volume lane) ------------------------------------
            // AIDEV-NOTE: the stop and the restart stay HERE rather than in the window's
            // plan: an application's serving release that cannot be started again is
            // stamped error on the APPLICATION record, a policy only this lane has. The
            // window still owns the protected status, so it can never outlive a failure.
            //
            // AIDEV-NOTE: only the daemon's archive of a container's named volumes needs the app stopped for the whole
            // copy: it is no point in time. The declared host volumes are held still for their snapshot's instant
            // alone (SnapshotPause: the kind's, its game package's or its own setting's say, else a stop) and archived
            // from the read-only snapshots once the app runs again; weaker than a stopped app's files only where the app's
            // own setting asks it (fork D, 2026-12-01).
            payload = BackupManifest.PAYLOAD_VOLUME_TARS;
            boolean cold = !volumes.isEmpty();
            boolean holds = InstanceVolumes.keepsAny(instanceId);
            SnapshotPause pause = SnapshotInstant.pauseFor(resolved.handler(), owner, wasRunning, cold, holds);
            boolean stops = pause == SnapshotPause.STOPPED;
            String prior = wasRunning ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED;
            boolean stopped = false;
            boolean owesStart = false;
            Instant stoppedAt = null;
            Exception captureFailure = null;
            // AIDEV-NOTE: BG8 wave 4: Docker's own volumes go to a Borg repository read by name while the app stands
            // stopped, so the sending runs HERE, inside the claim and the stop; the finally below starts the app again
            // however it ended (sent, failed, Stop). Its failure is thrown once the app was started.
            boolean sendsStopped = attempt.begun != null && cold;
            RuntimeException notSent = null;
            Instant restartedAt = null;
            InstanceVolumes.Held[] held = new InstanceVolumes.Held[1];
            this.instances.leases().requireFence(resolved.serverId());
            ImageIdentity knownImage = applicationImage;
            try {
                // AIDEV-NOTE: nothing but the stop, the window's stamps, the daemon's named volumes and the snapshot
                // lies between the stop and the start (BG2d, 2026-12-17): what the app runs is read before it stops.
                imageHolder.add(application ? Objects.requireNonNull(knownImage)
                    : support.imageIdentity(resolved.spec()));
                if (stops) {
                    // Marked before the stop: a restart of Hohenheim that cuts the capture off starts it again.
                    InstanceService.owesCaptureStart(runtimeId, true);
                    owesStart = true;
                    stoppedAt = Now.instant();
                    TenantWrites.inAuthorizedOperation(() -> this.instances.stop(runtimeId));
                    stopped = true;
                }
                InstanceMaintenanceWindow.run(this.instances, resolved,
                    new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_CAPTURING, false,
                        stops ? InstanceModel.STATUS_STOPPED : prior, false,
                        InstanceMaintenanceWindow.Failure.HAND_BACK),
                    () -> {
                        Files.createDirectories(staging);
                        List<VolumeSnapshotSupport.CapturedVolume> volumeTars = attempt.begun != null ? List.of()
                            : support.captureVolumes(resolved.spec(), volumes, staging, cap);
                        capturedHolder.add(volumeTars);
                        if (holds) {
                            held[0] = SnapshotInstant.take(owner, pause, () -> holdFolders(attempt, instanceId,
                                serverName));
                        }
                    });
                if (sendsStopped) {
                    attempt.held = held[0];
                    Map<String, String> named = new LinkedHashMap<>();
                    support.daemonVolumeNames(resolved.spec(), volumes).values().forEach(daemonName ->
                        named.put(daemonName, BorgBackupTree.VOLUMES + "/" + (named.size() + 1)));
                    try {
                        handOverToRepository(attempt, instanceId, owner, imageHolder.get(0), applicationEntry,
                            applicationFiles, staging, started, null,
                            null, new BorgVolumes(volumes, named));
                        attempt.sent = BorgBackups.send(Objects.requireNonNull(attempt.borg), attempt.run,
                            attempt.keepsFailed);
                    } catch (RuntimeException ended) {
                        // However the sending ended (refused, stopped, let go, not followed), its helper is stopped
                        // before the app starts again: what it read from then on would be no stopped app's, and an
                        // archive a later follower finds must never hold that. Said once the app was started again.
                        if (attempt.borg != null) {
                            try {
                                BorgHelper.stop(Objects.requireNonNull(attempt.repository).serverName(),
                                    attempt.borg.begun().helper());
                            } catch (RuntimeException notStopped) {
                                ended.addSuppressed(notStopped);
                            }
                        }
                        notSent = ended;
                    }
                }
            } catch (IOException | RuntimeException error) {
                captureFailure = error;
                Violations refused = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                    "instance_backup_failed", owner, null).withArg("reason", captureWords(owner, error, work)));
                refused.initCause(error);
                throw refused;
            } finally {
                try {
                    if (stopped) {
                        // AIDEV-NOTE: the RUNTIME the capture stopped comes back as it was, never a new
                        // build of it. deploy() folds a source-deploying workspace into WorkspaceBuilds
                        // (checkout + build + restart), so a workspace whose current source does not
                        // build could never be backed up; deployWorkload started the last built image.
                        // Since BG2d (2026-12-17) not even a new container where its driver can tell how it was
                        // made (Docker): the one it was stopped in is started (startCaptured), a release's too.
                        TenantWrites.inAuthorizedOperation(() -> this.instances.startCaptured(runtimeId));
                        restartedAt = Now.instant();
                    }
                } catch (RuntimeException restartFailed) {
                    release(held[0]);
                    FileTrees.deleteQuietly(staging);
                    if (application) {
                        InstanceOperationGuard.stampError(this.instances.leases(), instanceId,
                            resolved.serverId(), owner.get(InstanceModel.NAME),
                            InstanceOperationGuard.startFailureOf(restartFailed),
                            HohenheimViolations.reasonOf(restartFailed));
                    }
                    Microcopy notRestarted = notRestarted(restartFailed);
                    if (attempt.sent == null && notSent == null) {
                        failedRow(attempt, instanceId, targetId, started, null, stored(notRestarted));
                    }
                    if (captureFailure != null || notSent != null) {
                        restartFailed.addSuppressed(captureFailure != null ? captureFailure : notSent);
                    }
                    // The caller is told in the row's words; the failure (the capture's beside it) stays its cause.
                    Violations refused = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                        "instance_backup_failed", owner, null).withArg("reason", notRestarted));
                    refused.initCause(restartFailed);
                    throw refused;
                } finally {
                    // Its start was tried, or its stop failed and was said so: nothing is owed to a restart.
                    if (owesStart) {
                        InstanceService.owesCaptureStart(runtimeId, false);
                    }
                }
                if (captureFailure != null) {
                    release(held[0]);
                    FileTrees.deleteQuietly(staging);
                    failedRow(attempt, instanceId, targetId, started, null,
                        stored(captureWords(owner, captureFailure, work)));
                }
            }
            if (notSent != null) {
                throw notSent;
            }
            if (attempt.sent != null) {
                // How long it stood stopped is known only once it runs again: its row says so from then on.
                recordTaken(attempt.sent, SnapshotInstant.Taken.of(owner, pause, true, stoppedAt == null
                    || restartedAt == null ? null : Duration.between(stoppedAt, restartedAt)), attempt.run,
                    String.valueOf((Object) owner.get(InstanceModel.NAME)));
                return attempt.sent;
            }
            taken = pause == null && !holds ? null : SnapshotInstant.Taken.of(owner, pause, cold,
                stoppedAt == null ? null : Duration.between(stoppedAt, Now.instant()));
            // The host volumes are read from their snapshots now that the app runs again: straight into the archive
            // below for a backup, held until it is written; into a folder of their own for a move, since a container
            // volume's tar is named by its settings key.
            if (held[0] != null && attempt.begun != null) {
                // A Borg repository reads the copies themselves, once the claim is let go: none is archived here.
                attempt.held = held[0];
            } else if (held[0] != null && attempt.move == null) {
                streamedVolumes = held[0];
            } else if (held[0] != null) {
                try (InstanceVolumes.Held snapshots = held[0]) {
                    hostVolumes.addAll(snapshots.archive(Files.createDirectories(staging.resolve("host-volumes")),
                        cap));
                } catch (IOException | RuntimeException error) {
                    throw captureFailed(attempt, instanceId, targetId, started, owner, staging, error);
                }
            }
            Set<String> capturedNames = new HashSet<>();
            hostVolumes.forEach(volume -> capturedNames.add(volume.name()));
            for (InstanceVolumes.Held whole : Arrays.asList(attempt.held, streamedVolumes)) {
                if (whole != null) {
                    whole.copies().forEach(copy -> capturedNames.add(copy.getKey().get(InstanceVolumeModel.NAME)));
                }
            }
            if (application && !applicationVolumes(instanceId).keySet().equals(capturedNames)) {
                release(attempt.held);
                release(streamedVolumes);
                throw captureFailed(attempt, instanceId, targetId, started, owner, staging,
                    new IOException("Application folder capture is incomplete"));
            }
        }
        if (attempt.begun != null) {
            return handOverToRepository(attempt, instanceId, owner, imageHolder.get(0), applicationEntry,
                applicationFiles, staging, started, taken, guestHold == null ? null
                    : new Guest(guestHold, Objects.requireNonNull(guestFacts), resolved.spec().rootDiskGb()), null);
        }
        // The app's own folders, each held at an instant of its own now: no computer and not the app stops for them.
        // A backup reads them straight into its archive; a move carries their tars.
        List<SharedFolders.ArchivedFolder> folders = List.of();
        SharedFolders.HeldFolders heldFolders = null;
        try {
            if (ownedFolders.isEmpty()) {
                folders = List.of();
            } else if (attempt.move == null) {
                heldFolders = SharedFolders.holdOwned(ownedFolders);
            } else {
                folders = SharedFolders.archiveOwned(ownedFolders, Files.createDirectories(staging.resolve("folders")),
                    cap);
            }
        } catch (IOException | RuntimeException error) {
            release(streamedVolumes);
            throw captureFailed(attempt, instanceId, targetId, started, owner, staging, error);
        }
        List<VolumeSnapshotSupport.CapturedVolume> captured = capturedHolder.get(0);
        ImageIdentity image = imageHolder.get(0);
        try {
            requireWithinCap(owner, work, cap, captured, disks, hostVolumes, folders);
        } catch (Violations outgrown) {
            release(streamedVolumes);
            release(heldFolders);
            FileTrees.deleteQuietly(staging);
            failedRow(attempt, instanceId, targetId, started, null, stored(pastRoom(owner, work)));
            throw outgrown;
        }
        // Everything the manifest says of the app beside its payloads, read while its claim is held.
        AppFacts facts;
        try {
            facts = appFacts(owner, image, payload, applicationEntry);
        } catch (RuntimeException unread) {
            release(streamedVolumes);
            release(heldFolders);
            throw captureFailed(attempt, instanceId, targetId, started, owner, staging, unread);
        }
        if (attempt.move != null) {
            try {
                attempt.move.write(buildManifest(facts, captured, disks, hostVolumes, folders, Map.of()),
                    payloadFiles(applicationFiles, captured, disks, hostVolumes, folders));
            } catch (IOException error) {
                throw HohenheimViolations.instanceRefusal("instance_backup_failed", resolved.row(), error);
            } finally {
                FileTrees.deleteQuietly(staging);
            }
            return 0;
        }
        List<InstanceVolumes.Held.Stream> volumeStreams = streamedVolumes == null ? List.of()
            : streamedVolumes.volumeStreams(streamCap);
        List<InstanceVolumes.Held.Stream> folderStreams = heldFolders == null ? List.of()
            : heldFolders.streams(streamCap);

        // -- what the archive and its sending take over (workload already back up) --
        // AIDEV-NOTE: the controller token leads the object key because a backup TARGET is
        // shared infrastructure too: two controllers whose instance #1 backed up in the same
        // second would otherwise write the same object. Existing rows keep their stored key
        // (remote_key is data, not a derivation), so nothing already uploaded is orphaned.
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        String key;
        try {
            attempt.run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_snapshot_taken")
                .withArg("count", hostVolumes.size() + volumeStreams.size() + folderStreams.size())
                .withArg("at", started));
            // Said once the snapshot established it: the app kept running for it, so it runs while this sends.
            Microcopy lead = taken == null ? null
                : leadOf(taken, String.valueOf((Object) owner.get(InstanceModel.NAME)));
            if (lead != null) {
                attempt.run.lead(lead);
            }
            backup.set(InstanceBackupModel.INSTANCE_ID, instanceId);
            backup.set(InstanceBackupModel.TARGET_ID, targetId);
            backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
            backup.set(InstanceBackupModel.STARTED_AT, started);
            Models.get(InstanceBackupModel.class).save(backup);
            // AIDEV-NOTE: the row id is part of the object key, and the row is saved FIRST so
            // it can be -- the snapshot lanes' fix applied to the third lane. The stamp
            // resolves to the SECOND, so two backups of one instance inside the same second
            // used to write the SAME object (target.store overwrites): two COMPLETE rows over
            // one artifact, and retention deleting the older row removed the payload the
            // SURVIVING row still pointed at. Same hazard, same fix, all three lanes.
            key = ControllerIdentity.token() + "/instance-" + instanceId + "/" + stamp
                + "-" + backup.get(InstanceBackupModel.ID) + ".hib";
            backup.set(InstanceBackupModel.REMOTE_KEY, key);
            Models.get(InstanceBackupModel.class).saveWritten(backup);
        } catch (RuntimeException unrecorded) {
            // The held snapshots and the staging go with a backup that never got as far as its archive.
            release(streamedVolumes);
            release(heldFolders);
            FileTrees.deleteQuietly(staging);
            throw unrecorded;
        }
        attempt.sending = new Sending(instanceId, targetId, Objects.requireNonNull(target, "a backup's target"),
            resolved.row(), backup, key, staging, inPlace, counted == null ? BackupStorages.UNCOUNTED_LENGTH
                : counted.total(), payloadFiles(applicationFiles, captured, disks, hostVolumes, List.of()), captured,
            disks, hostVolumes, streamedVolumes, volumeStreams, heldFolders, folderStreams,
            InstanceVolumes.writeOnceFor(instanceId), facts, taken, room);
        return backup.get(InstanceBackupModel.ID);
    }

    /**
     * What a capture hands to its sending: held copies, the work folder and everything read of the app under its claim.
     * The sending asks the app itself nothing, which may be changed, stopped or released meanwhile.
     *
     * @param runtime        the record whose workload was captured, which a failure names
     * @param backup         the backup's stored row, sending
     * @param inPlace        the folder its archive is written in place in, null for a storage that takes it as written
     * @param expected       how many bytes the storage is told to expect
     * @param files          the staged payload files by their archive entry
     * @param heldVolumes    the held kept folders {@code volumeStreams} read, null when none is held
     * @param heldFolders    the held shared folders {@code folderStreams} read, null when it owns none
     * @param writeOnce      its folders whose files never change, whose new files are sent before the archive
     * @param taken          how the app was held still, null when nothing was
     * @param room           what the backup needed beside what was free
     */
    private record Sending(int instanceId, @Nullable Integer targetId, @NonNull StorageAdapter target,
                           @NonNull Row runtime, @NonNull Row backup, @NonNull String key, @NonNull Path staging,
                           @Nullable Path inPlace, long expected, @NonNull Map<String, Path> files,
                           @NonNull List<VolumeSnapshotSupport.CapturedVolume> captured,
                           @NonNull List<NativeSnapshotSupport.ExportedDisk> disks,
                           @NonNull List<InstanceVolumes.Archived> hostVolumes,
                           InstanceVolumes.@Nullable Held heldVolumes,
                           @NonNull List<InstanceVolumes.Held.Stream> volumeStreams,
                           SharedFolders.@Nullable HeldFolders heldFolders,
                           @NonNull List<InstanceVolumes.Held.Stream> folderStreams, @NonNull List<Row> writeOnce,
                           @NonNull AppFacts facts,
                           SnapshotInstant.@Nullable Taken taken, @NonNull Map<String, Object> room) {

        /** Lets the held copies go, each once. */
        private void letGo() {
            release(this.heldVolumes);
            release(this.heldFolders);
        }
    }

    /** Ends a backup whose capture was made and whose sending never began: nothing of it stays but its failed row. */
    private void abandon(@NonNull Attempt attempt) {
        Sending unsent = attempt.sending;
        if (unsent == null) {
            return;
        }
        attempt.sending = null;
        unsent.letGo();
        FileTrees.deleteQuietly(unsent.staging());
        unsent.backup().set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
        unsent.backup().set(InstanceBackupModel.REMOTE_KEY, null);
        unsent.backup().set(InstanceBackupModel.ERROR, stored(HohenheimMicrocopy.VIOLATIONS.of(
            "backup_not_sent")));
        unsent.backup().set(InstanceBackupModel.FINISHED_AT, Now.instant());
        publish(unsent.backup());
    }

    /**
     * The sending of a file storage's backup: its archive written from the held copies, read back and kept, beside
     * whatever the app does meanwhile; the caller holds the app's backup turn, and the app's claim only when an
     * operation of its own does.
     *
     * @return the backup's row id
     */
    private int send(@NonNull Sending sent, @NonNull Attempt attempt) {
        int instanceId = sent.instanceId();
        Integer targetId = sent.targetId();
        StorageAdapter storage = sent.target();
        Row backup = sent.backup();
        String key = sent.key();
        SnapshotInstant.Taken taken = sent.taken();
        // AIDEV-NOTE: in place the archive is written on the storage under its key's partial name, which no list
        // counts (BackupStorages.list) and every removal of the key removes with it (BackupStorages.delete, so the
        // boot settle of an interrupted row too), and is renamed to its key only once it was read back whole.
        // Elsewhere it lies nowhere here: the storage takes it as it is written, and has nothing under the key before
        // its last byte.
        // Whether every byte was handed to the storage and the checksum is on the row: only then may the key name it.
        boolean[] sending = new boolean[1];
        AtomicBoolean stopAsked = new AtomicBoolean();
        Path archive = sent.inPlace() != null ? BackupStorages.partialFile(sent.inPlace(), key) : null;
        WriteOnceFolders.Run neverChanging = new WriteOnceFolders.Run(sent.writeOnce());
        try {
            Map<String, Path> files = sent.files();
            List<BackupArchive.Streamed> streamed = new ArrayList<>();
            sent.volumeStreams().forEach(stream -> streamed.add(new BackupArchive.Streamed(
                BackupArchive.HOST_VOLUME_PREFIX + stream.file(), stream.source())));
            sent.folderStreams().forEach(stream -> streamed.add(new BackupArchive.Streamed(
                BackupArchive.FOLDER_PREFIX + stream.file(), stream.source())));
            List<WriteOnceFolders.Sent> lists = neverChanging.sent();
            try (OperationCall.StopListening listening = attempt.run.onStop(() -> stopAsked.set(true))) {
                WriteOnceFolders.send(neverChanging, storage, backup, () -> {
                    if (stopAsked.get()) {
                        throw new BackupArchive.Stopped();
                    }
                }, part -> { });
            }
            if (!lists.isEmpty()) {
                attempt.run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_new_files_sent")
                    .withArg("count", lists.stream().mapToInt(folder -> folder.made().sent()).sum())
                    .withArg("size", lists.stream().mapToLong(folder -> folder.made().sentBytes()).sum()));
            }
            BackupManifest[] made = new BackupManifest[1];
            BackupArchive.ManifestOf manifestOf = written -> {
                List<InstanceVolumes.Archived> allVolumes = new ArrayList<>(sent.hostVolumes());
                for (InstanceVolumes.Held.Stream stream : sent.volumeStreams()) {
                    allVolumes.add(InstanceVolumes.Archived.of(stream.row(), Path.of(stream.file()), Objects
                        .requireNonNull(written.get(BackupArchive.HOST_VOLUME_PREFIX + stream.file())).size()));
                }
                List<SharedFolders.ArchivedFolder> allFolders = new ArrayList<>();
                for (InstanceVolumes.Held.Stream stream : sent.folderStreams()) {
                    allFolders.add(Objects.requireNonNull(sent.heldFolders()).archived(stream.row(),
                        Path.of(stream.file()), Objects.requireNonNull(written.get(BackupArchive.FOLDER_PREFIX
                            + stream.file())).size()));
                }
                made[0] = buildManifest(sent.facts(), sent.captured(), sent.disks(), allVolumes, allFolders, written)
                    .withWriteOnce(WriteOnceFolders.entriesOf(lists));
                return made[0];
            };
            LongConsumer summarise = size -> {
                Map<String, Object> summary = new LinkedHashMap<>(made[0].toSummary());
                if (!lists.isEmpty()) {
                    summary.put(InstanceBackupModel.SUMMARY_WRITE_ONCE,
                        InstanceBackupModel.summaryOf(backup).get(InstanceBackupModel.SUMMARY_WRITE_ONCE));
                }
                if (taken != null) {
                    taken.into(summary);
                }
                // The databases it used at the capture, by the facts that name them: what an app restored from it
                // waits for, also once the app and its databases are gone (RestoreWaits).
                summary.put(InstanceBackupModel.SUMMARY_DATABASES, sent.facts().databases());
                if (!sent.room().isEmpty()) {
                    summary.put(InstanceBackupModel.SUMMARY_ROOM, sent.room());
                }
                backup.set(InstanceBackupModel.SUMMARY, summary);
                backup.set(InstanceBackupModel.SIZE_BYTES, size);
            };
            long size;
            String localSha = null;
            // A Stop is offered while the archive is written, which a stop ends cleanly at its next write, also where
            // its storage takes it meanwhile: a storage told no end keeps nothing. Never while it is read back.
            try (OperationCall.StopListening listening = attempt.run.onStop(() -> stopAsked.set(true))) {
                if (archive != null) {
                    Files.createDirectories(archive.getParent());
                    size = BackupArchive.create(files, streamed, manifestOf, archive, BackupKeys.of(keyring()),
                        stopAsked::get);
                } else {
                    BackupStorages.Sent stored = BackupStorages.storeWriting(storage, key, sent.expected(),
                        out -> BackupArchive.write(files, streamed, manifestOf, out, BackupKeys.of(keyring()),
                            stopAsked::get),
                        whole -> {
                            if (stopAsked.get()) {
                                throw new BackupArchive.Stopped();
                            }
                            // Before its storage is told the end: whatever ends this process or the storage from here
                            // on, what lies there can be judged.
                            summarise.accept(whole.size());
                            backup.set(InstanceBackupModel.SHA256, whole.sha256());
                            Models.get(InstanceBackupModel.class).saveWritten(backup);
                            sending[0] = true;
                        });
                    size = stored.size();
                    localSha = stored.sha256();
                }
            }
            if (stopAsked.get()) {
                // Asked while the archive was closed, after its last write: still stopped, as offered.
                throw new BackupArchive.Stopped();
            }
            // Read whole: the snapshots are let go before the archive is read back.
            sent.letGo();
            String storedSha;
            if (archive != null) {
                summarise.accept(size);
                // Read back where it lies, as a restore reads it, before its key names it.
                storedSha = BackupArchive.readBack(archive, BackupKeys.of(keyring()));
                BackupStorages.commitPartial(storage, archive, key);
                attempt.run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_file_sent").withArg("size", size));
            } else {
                attempt.run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_file_sent").withArg("size", size));
                // Verification observes TARGET state: the committed artifact, re-hashed
                // by/at the target -- never what the writing counted.
                storedSha = BackupStorages.storedSha256(storage, key);
                if (!storedSha.equals(localSha)) {
                    throw new IOException("Stored artifact does not match what was uploaded");
                }
            }
            attempt.run.stepDone(HohenheimMicrocopy.INSTANCE.of("back_up_file_found"));
            // AIDEV-NOTE: a NARROW write, never Models.save of the row held here. The row
            // was created before the archive/encrypt/upload/verify phase, which is a
            // network transfer measured in minutes; a whole-row save rewrites every
            // column back to its creation-time value and reports the backup complete.
            // Written once the instance's claim is let go, by an operation of the caller's own that holds it too: a
            // client restoring the backup it saw complete is never refused by it.
            backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            backup.set(InstanceBackupModel.SHA256, storedSha);
            if (taken != null) {
                // The answer of every surface says how the app was held still for it, as the backup's read does.
                OperationTold.tell(taken.words());
            }
            backup.set(InstanceBackupModel.FINISHED_AT, Now.instant());
            neverChanging.complete();
            WriteOnceFolders.tell(instanceId, lists);
            this.instances.operations().afterRelease(instanceId, () -> {
                publish(backup);
                pruneForRetention(instanceId, targetId, storage);
                ReleaseCopies.afterBackup(instanceId);
            });
        } catch (IOException | RuntimeException error) {
            if (sending[0] && !stopAsked.get() && BackupStorages.Failure.unanswered(error)) {
                // Nobody could look: the archive stays where it may lie, and is judged once its storage answers.
                Microcopy waits = UploadLedger.uncheckedWords(targetId);
                backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UNCHECKED);
                backup.set(InstanceBackupModel.ERROR, stored(waits));
                this.instances.operations().afterRelease(instanceId, () -> publish(backup));
                throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "The storage stopped answering before "
                    + key + " was read back", waits);
            }
            // Cleanup must leave NOTHING a later restore would accept: remove the
            // artifact (and its staging debris) and leave the row FAILED.
            //
            // AIDEV-NOTE: RuntimeException is in the net because the target's own
            // refusals are Violations (the destination host quarantined mid-upload, say).
            // Catching only IOException left the row stuck in UPLOADING forever -- a
            // status that claims an upload is still running when nothing is. Nothing is
            // swallowed: a named refusal is rethrown UNCHANGED so its identity survives,
            // anything else becomes the instance_backup_failed refusal naming it.
            boolean left = false;
            WriteOnceFolders.drop(backup, storage);
            try {
                BackupStorages.delete(storage, key);
                if (archive != null) {
                    Files.deleteIfExists(archive);
                }
                backup.set(InstanceBackupModel.REMOTE_KEY, null);
            } catch (IOException | RuntimeException cleanupFailed) {
                // Its failed row keeps the key, so the removal is done once the storage answers (sweepLeftovers).
                left = true;
                Blast.log("BACKUP: could not remove partial artifact", key);
            }
            // Asked, or thrown: a tar whose archive stopped taking it ends as a failure of its own.
            boolean stopped = stopAsked.get() || BackupArchive.Stopped.in(error);
            if (stopped && !left) {
                // A person's stop ended it while its archive was written: its partial file is gone above, and so
                // is its row, so nothing of it is kept and nothing reads as a failed backup.
                Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.ID.eq(backup.get(InstanceBackupModel.ID))).delete();
                throw OperationRuns.stopped(HohenheimMicrocopy.INSTANCE.of("back_up_stopped_file"));
            }
            if (attempt.keepsFailed || left) {
                backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
                backup.set(InstanceBackupModel.ERROR, ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, instanceId,
                    error));
                backup.set(InstanceBackupModel.FINISHED_AT, Now.instant());
                this.instances.operations().afterRelease(instanceId, () -> publish(backup));
            } else {
                // Nothing of it stays: its caller is answered why, and no failed row waits to be deleted.
                Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.ID.eq(backup.get(InstanceBackupModel.ID))).delete();
            }
            if (stopped) {
                throw OperationRuns.stopped(HohenheimMicrocopy.INSTANCE.of("back_up_stopped_file"));
            }
            if (error instanceof Violations refused) {
                throw refused;
            }
            throw HohenheimViolations.instanceRefusal("instance_backup_failed", sent.runtime(), error);
        } finally {
            neverChanging.close();
            sent.letGo();
            FileTrees.deleteQuietly(sent.staging());
        }
        // The retention sweep follows the completed row above.
        Blast.log("BACKUP: instance", instanceId, "exported to", key);
        return backup.get(InstanceBackupModel.ID);
    }

    /**
     * Ends a capture that failed once the workload runs again: its staging gone, its failed row written in the words
     * the caller is refused in.
     *
     * @return the refusal to throw, the failure its cause
     */
    private @NonNull Violations captureFailed(@NonNull Attempt attempt, int instanceId,
                                              @Nullable Integer targetId, @NonNull Instant started,
                                              @NonNull Row owner, @NonNull Path staging, @NonNull Exception error) {
        FileTrees.deleteQuietly(staging);
        Microcopy why = captureWords(owner, error, staging.getParent());
        failedRow(attempt, instanceId, targetId, started, null, stored(why));
        Violations refused = Violations.ofForm(HohenheimViolations.instanceRefusalText(
            "instance_backup_failed", owner, null).withArg("reason", why));
        refused.initCause(error);
        return refused;
    }

    /** @return every payload file of a capture by the name its archive entry takes */
    private static @NonNull Map<String, Path> payloadFiles(@NonNull Map<String, Path> applicationFiles,
                                                           @NonNull List<VolumeSnapshotSupport.CapturedVolume> captured,
                                                           @NonNull List<NativeSnapshotSupport.ExportedDisk> disks,
                                                           @NonNull List<InstanceVolumes.Archived> hostVolumes,
                                                           @NonNull List<SharedFolders.ArchivedFolder> folders) {
        Map<String, Path> files = new LinkedHashMap<>(applicationFiles);
        for (VolumeSnapshotSupport.CapturedVolume volume : captured) {
            files.put(volume.file().getFileName().toString(), volume.file());
        }
        for (NativeSnapshotSupport.ExportedDisk disk : disks) {
            files.put(BackupArchive.DISK_PREFIX + disk.file().getFileName(), disk.file());
        }
        for (InstanceVolumes.Archived volume : hostVolumes) {
            files.put(BackupArchive.HOST_VOLUME_PREFIX + volume.file().getFileName(), volume.file());
        }
        for (SharedFolders.ArchivedFolder folder : folders) {
            files.put(BackupArchive.FOLDER_PREFIX + folder.file().getFileName(), folder.file());
        }
        return files;
    }

    /**
     * The outcome of a restore-to-new: the record that was created, and everything the
     * archive named that this controller could NOT bring back.
     *
     * AIDEV-NOTE: the list is the whole point of the return type. A restore that drops a
     * template binding, a variable row or a config file and answers with a bare id is the
     * silent-degradation shape this lane was built to remove -- so the id never travels
     * without the losses beside it, and the CMS toast renders both. The entries are
     * operator DIAGNOSTICS (the register of {@code InstanceBackupModel.ERROR} and the
     * activity details), not localized UI copy: they name records, paths and versions
     * this controller does not have, which no catalog can translate.
     *
     * @param notRestored one sentence per thing the archive declared and restore skipped
     * @param movedPorts  each fixed host port the target host already held, now one it picks ("game 30000/tcp")
     * @param poolMoved   the words saying the copy landed on another storage pool than its backup named, or null
     * @param foldersLeft the words naming the folders of the app the backup carries and the new app does not get (a
     *                    restored app holds no folder allowance, ApplicationKind.withoutOperatorSettings), or null;
     *                    said apart from {@link #notRestored}, so {@link #complete} does not count them
     */
    /** @param foldersPlaced each folder that went on another area than its source's, said by name */
    public record Restored(int instanceId, @NonNull List<String> notRestored, @NonNull List<String> movedPorts,
                           @Nullable Microcopy poolMoved, @Nullable Microcopy foldersLeft,
                           @NonNull List<Microcopy> foldersPlaced) {

        /** A restore that leaves no folder behind and placed every folder where its source's was. */
        public Restored(int instanceId, @NonNull List<String> notRestored, @NonNull List<String> movedPorts,
                        @Nullable Microcopy poolMoved) {
            this(instanceId, notRestored, movedPorts, poolMoved, null, List.of());
        }

        /** Whether the restored record is everything the archive described. */
        public boolean complete() {
            return this.notRestored.isEmpty();
        }

        /** The losses as one operator-readable line ("" when there are none). */
        public @NonNull String describeLosses() {
            return String.join("; ", this.notRestored);
        }
    }

    /**
     * A copy's restored settings for a host, judged as it lands beside its original: each fixed host port another
     * owner already claims there turned into one the host picks itself, and a fixed MAC address another machine of
     * this controller holds given up, so the daemon mints the copy its own; every free one kept as it was.
     *
     * AIDEV-NOTE: restore-to-new and copy (plan section 72): beside its original on the same host the copy's first
     * deploy was refused on the original's numbers. An in-place restore keeps its record's ports and MAC, which its
     * own claims hold. The single-port shape is read only for a kind publishing through it
     * ({@link InstanceKindHandler#portSettings}). The MAC is judged by the one holder rule a settings write asks
     * ({@link InstanceDeclarations#macHolder}): before it, the save of a restore whose original still ran was refused
     * {@code mac_address_taken}, the copy never made.
     *
     * @param settings  the settings to store, a copy when a port moved or the MAC was given up
     * @param moved     one "name port/protocol" per port that now takes a free one
     * @param givenUpMac the fixed MAC the copy no longer declares, null when it kept its own or declared none
     * @param macHolder the machine holding {@code givenUpMac}, null with it
     */
    record CopyIdentity(@NonNull Map<String, Object> settings, @NonNull List<String> moved,
                        @Nullable String givenUpMac, @Nullable String macHolder) {

        /** @return the copy's ports and MAC on {@code serverId} */
        static @NonNull CopyIdentity of(@NonNull InstanceKindHandler kind, @NonNull Map<String, Object> restored,
                                        int serverId) {
            Map<String, Object> settings = new LinkedHashMap<>(restored);
            List<String> moved = new ArrayList<>();
            List<PublishedPort> ports = new ArrayList<>();
            for (PublishedPort port : PublishedPort.of(restored)) {
                boolean held = port.hostPort() != null && PortLedger.rivalHolder(serverId,
                    port.loopback() ? PublishedPort.LOOPBACK : "", port.hostPort(), port.protocol(), null, null) != null;
                ports.add(held ? port.withoutHostPort() : port);
                if (held) {
                    moved.add(port.name() + " " + port.hostPort() + "/" + port.protocol());
                }
            }
            if (!moved.isEmpty()) {
                settings.put(PublishedPort.FIELD, PublishedPort.toSettings(ports));
            }
            String hostPort = DockerContainerKind.HOST_PORT.getName();
            PortPublication single = kind.portSettings().contains(hostPort)
                ? DockerContainerKind.publicationOf(restored) : null;
            Integer fixed = single == null ? null : single.declaredHostPort();
            if (fixed != null && PortLedger.rivalHolder(serverId, single.ledgerBindAddress(), fixed, single.protocol(),
                    null, null) != null) {
                settings.remove(hostPort);
                moved.add(hostPort + " " + fixed + "/" + single.protocol());
            }
            String mac = GuestMacAddress.of(restored);
            Row holder = mac == null ? null : InstanceDeclarations.macHolder(mac, null);
            if (holder != null) {
                settings.remove(GuestMacAddress.SETTING);
            }
            return new CopyIdentity(moved.isEmpty() && holder == null ? restored : settings, List.copyOf(moved),
                holder == null ? null : mac, holder == null ? null : String.valueOf((Object) holder.get(
                    InstanceModel.NAME)));
        }

        /** Names the fixed MAC the copy gave up in {@code notRestored}, when it gave one up. */
        void noteMac(@NonNull List<String> notRestored) {
            if (this.givenUpMac != null) {
                notRestored.add("fixed MAC address " + this.givenUpMac + ": " + this.macHolder + " holds it, so this"
                    + " copy gets its own from its host; set one on its Configuration if the network reserves one");
            }
        }
    }

    /**
     * What a tenant's restore-to-new is bound to: the caller, the source instance's host and environment, and the
     * approved template the restored record must carry.
     */
    private record TenantRestore(@NonNull AccessContext ctx, int serverId, @Nullable Integer environmentId,
                                 int templateId) {
    }

    /**
     * The tenant half of restore-to-new, or null for an operator or the system: the create funnel's own gates over
     * the backup's source instance, asked BEFORE anything of the backup's target resolves, so a tenant learns nothing
     * of the control plane's backup configuration.
     *
     * AIDEV-NOTE: a tenant restores only a backup of an instance it still holds BACKUPS on, onto that instance's own
     * host, into that instance's environment when it has one (Projects.createInto then pins the creation owner the
     * quota charges and the manage grant names, as it does for a create into that environment), and only while the
     * source's template is approved: the create authority, placement and approved-template gates createFromTemplate
     * asks, the source standing in for the create form.
     *
     * @throws DomainRefusal INSTANCE_NOT_PERMITTED, BACKUP_SOURCE_GONE or BACKUP_RESTORE_TEMPLATE_REQUIRED
     * @throws Violations {@code instance_create_not_permitted} or {@code template_not_approved}
     */
    private @Nullable TenantRestore tenantRestore(@NonNull Row backup) {
        if (TenantWrites.actsAsOperator()) {
            return null;
        }
        AccessContext ctx = TenantWrites.acting();
        Integer sourceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        if (ctx == null || !HohenheimAccess.hasInstanceCapability(ctx, sourceId, HohenheimCapabilities.BACKUPS)) {
            throw new DomainRefusal(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED,
                "restore-to-new of backup " + backup.get(InstanceBackupModel.ID) + " without backups on its instance")
                .asFinalReport();
        }
        Row source = Models.get(InstanceModel.class).findById(sourceId);
        if (source == null) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_SOURCE_GONE,
                "backup " + backup.get(InstanceBackupModel.ID) + " names instance " + sourceId + ", which is gone")
                .asFinalReport();
        }
        if (!HohenheimAccess.canCreateInstances(ctx)) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("instance_create_not_permitted"));
        }
        Integer templateId = source.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId == null ? null : Models.get(InstanceTemplateModel.class).findById(templateId);
        if (template == null) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_RESTORE_TEMPLATE_REQUIRED,
                "instance " + sourceId + " has no template a tenant restore could be bound to").asFinalReport();
        }
        checkRestore(() -> InstanceTemplates.requireSelectable(template, ctx));
        return new TenantRestore(ctx, HostModel.canonicalHostId(source.get(InstanceModel.HOST_ID)),
            source.get(InstanceModel.ENVIRONMENT_ID), templateId);
    }

    private @NonNull RuntimeException prerequisite(@NonNull Microcopy words) {
        return this.prerequisite.apply(Violations.ofForm(words));
    }

    private void checkRestore(@NonNull Runnable check) {
        try {
            check.run();
        } catch (Violations refused) {
            throw this.prerequisite.apply(refused);
        }
    }

    /**
     * One host a restore could land on, as the restore's host pick shows it.
     *
     * @param refusal the placement gate's reason this host cannot take the restore, null when it can
     */
    public record Destination(int serverId, @NonNull String name, @Nullable Microcopy refusal) {
    }

    /**
     * Every host, each with the verdict {@link #restoreToNew} would give it for this backup's kind and install media.
     *
     * AIDEV-NOTE: the SAME call the restore's gate makes ({@link #destinationRefusal}), so the pick and the write
     * cannot disagree; the kind and the media come from the row's non-sensitive manifest summary, the archive is not
     * opened.
     */
    public static @NonNull List<Destination> destinationsFor(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        String kindId = Texts.stringOrNull(summary.get("kind"));
        InstanceKindHandler kind = InstanceKinds.getHandler(kindId);
        List<String> installMedia = new ArrayList<>();
        for (Object medium : RawValues.list(summary.get("install_media"))) {
            String name = Texts.stringOrNull(medium);
            if (name != null) {
                installMedia.add(name);
            }
        }
        List<Destination> destinations = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            Integer serverId = server.get(HostModel.ID);
            if (serverId == null) {
                continue;
            }
            destinations.add(new Destination(serverId, String.valueOf((Object) server.get(HostModel.NAME)),
                kind == null ? HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown").withArg("kind", kindId)
                    : destinationRefusal(serverId, kind, Map.of(), installMedia,
                        !InstanceBackupModel.hostVolumesOf(backup).isEmpty()
                            || !InstanceBackupModel.writeOnceOf(backup).isEmpty()
                            || !InstanceBackupModel.notKeptOf(backup).isEmpty()
                            || summary.get("volume_count") instanceof Number count && count.intValue() > 0)));
        }
        return destinations;
    }

    /**
     * Why this host cannot receive a restore of this kind: the kind-on-host placement verdict, then the install media
     * the backed-up machine had in its drives, which an import needs on the destination.
     *
     * AIDEV-NOTE: the import's own device override cannot drop the cdrom (Incus 7.3 refuses {@code type=none} on a
     * device with a boot priority), so a host without the ISO fails mid-import with "Storage volume not found". The
     * operator's way out is to detach the media and back up again, or to pick the host that holds them.
     *
     * @param settings the restored settings, empty where the archive is not opened (the pick)
     * @param declaresVolumes whether the backup carries host volumes, which the restored record will declare
     * @return the first refusal, null when the host takes it
     */
    static @Nullable Microcopy destinationRefusal(int serverId, @NonNull InstanceKindHandler kind,
                                                          @NonNull Map<String, Object> settings,
                                                          @NonNull List<String> installMedia, boolean declaresVolumes) {
        // The record does not exist yet, so the owner it will be CHARGED to is asked for through the create hook's
        // own derivation -- never a second spelling.
        Microcopy placement = InstancePlacement.kindRefusalOn(serverId, kind, InstanceQuota.creationBucket(), settings,
            declaresVolumes);
        if (placement != null || installMedia.isEmpty()) {
            return placement;
        }
        List<String> absent = new InstallMedia().absentOn(serverId, installMedia);
        return absent.isEmpty() ? null : HohenheimMicrocopy.VIOLATIONS.of("restore_install_media_missing")
            .withArg("media", String.join(", ", absent)).withArg("host", HostModel.labelOf(serverId));
    }

    /**
     * Restore a completed backup to a NEW instance: verify everything (target sha,
     * GCM authentication, per-payload checksums, kind, admission, capacity) BEFORE
     * creating anything, then run the full create story -- record save (quota
     * reservation), control-plane re-materialization, volume restore, fenced deploy.
     *
     * @param newName name for the new instance, or null for a derived one
     * @param serverSpelling target host (any canonical spelling), or null to let placement pick one; never the
     *                       source host by default, because a restore elsewhere is the recovery for a dead one. A
     *                       tenant's restore ignores it and lands on the source's own host ({@link #tenantRestore}).
     * @return the NEW instance, deployed and running, with whatever could not be restored
     * @throws Violations naming the refusal or failure
     * @throws DomainRefusal a tenant gate's refusal, or BACKUP_RESTORE_HOST_REFUSED when the source's host cannot take
     *                       a tenant's restore
     */
    public @NonNull Restored restoreToNew(int backupId, @Nullable String newName,
                                          @Nullable Object serverSpelling) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        if (backup == null || !InstanceBackupModel.isRestorable(backup)) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_not_restorable")
                .withArg("id", backupId));
        }
        // BEFORE the target resolves: a broken target answering backup_target_missing to a tenant would be a probe
        // into control-plane state.
        tenantRestore(backup);
        refuseComputerCopy(backup);
        // A Borg repository keeps no files under keys: its archive is read where it lies (BorgRestores).
        StorageAdapter target = BorgRestores.inRepository(backup) ? null
            : BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID));
        return restoreToNew(backup, target, newName, serverSpelling);
    }

    /**
     * Refuses a restore as a new guest of a computer's backup: a restore in place keeps it the same computer, a new
     * record from it would be a second, unowned one (Computers.copyRefusal).
     *
     * AIDEV-NOTE: a backup whose computer was purged names a record that is gone, so it is not recognised here.
     */
    private void refuseComputerCopy(@NonNull Row backup) {
        Integer sourceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        Microcopy computer = sourceId == null ? null : Computers.copyRefusal(Models.get(InstanceModel.class).find()
            .withTrashed().where(InstanceModel.ID.eq(sourceId)).first());
        if (computer != null) {
            throw prerequisite(computer);
        }
    }

    /** Explicit-target variant (tests, future re-target flows); a null target reads a Borg backup's repository. */
    public @NonNull Restored restoreToNew(@NonNull Row backup, @Nullable StorageAdapter target,
                                          @Nullable String newName,
                                          @Nullable Object serverSpelling) {
        if (!InstanceBackupModel.isRestorable(backup)) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_not_restorable")
                .withArg("id", backup.get(InstanceBackupModel.ID)));
        }
        TenantRestore tenant = tenantRestore(backup);
        refuseComputerCopy(backup);
        if (tenant == null) {
            return restoreToNewOwned(backup, target, newName, serverSpelling, null);
        }
        String environmentField = InstanceModel.ENVIRONMENT_ID.getName();
        return Projects.createInto(null, tenant.environmentId(), tenant.ctx(), null, environmentField, environmentField,
            () -> restoreToNewOwned(backup, target, newName, tenant.serverId(), tenant));
    }

    /** {@link #restoreToNew}'s body, run as the creation owner the restore charges. */
    private @NonNull Restored restoreToNewOwned(@NonNull Row backup, @Nullable StorageAdapter target,
                                                @Nullable String newName, @Nullable Object serverSpelling,
                                                @Nullable TenantRestore tenant) {
        String stamp = UtcStamp.now();
        Path staging = restoreStaging(backup, target, RESTORE_STAGING_PREFIX, stamp);
        Payload payload = null;
        try {
            // -- verification, before ANYTHING exists --------------------------
            try {
                if (target == null) {
                    payload = new RepositoryPayload(openRepository(backup));
                } else {
                    requirePinnedRoom(null, backup, target, staging.getParent(), 0L, new Counted(0, 0), false);
                    payload = new StreamedArchivePayload(pinVerified(backup, target, staging,
                        staging.resolve("kept")));
                }
            } catch (IOException corrupt) {
                throw this.prerequisite.apply(unreadableBackup(corrupt));
            }
            String name = newName != null && !newName.isBlank() ? newName
                : payload.manifest().instanceName() + "-restored-" + stamp;
            return restoreOpened(payload, staging, name, serverSpelling, tenant, backup.get(InstanceBackupModel.ID),
                sourceServerOf(backup), backup.get(InstanceBackupModel.INSTANCE_ID), null);
        } finally {
            if (payload != null) {
                payload.close();
            }
            FileTrees.deleteQuietly(staging);
        }
    }

    /**
     * @return a Borg backup's archive read for its restore (BorgRestores.open), nothing changed anywhere
     * @throws RuntimeException its refusal, as a restore's prerequisite
     */
    private BorgRestores.@NonNull Opened openRepository(@NonNull Row backup) {
        try {
            return BorgRestores.open(backup);
        } catch (Violations refused) {
            throw this.prerequisite.apply(refused);
        }
    }

    /** What a move does once the record it restored runs here; a throw takes the whole landing back. */
    @FunctionalInterface
    public interface Landed {

        void landed(int instanceId);
    }

    /**
     * A move's arrival: the code the app keeps, the server it comes from, what runs once its record exists and before
     * its first start, what runs once it runs here, what a move away left of it in this server's trash and this
     * server's name.
     *
     * @param source   the controller identity of the server it comes from, stored on the record until it landed
     * @param leftover the id of the app's leftover here, null for none: the code it still holds is taken over
     */
    private record Arrival(@NonNull String code, @NonNull String source, @NonNull Landed attach,
                           @NonNull Landed landed, @Nullable Integer leftover, @NonNull String here,
                           @Nullable Integer imageApp) {
    }

    /**
     * Restores an archive a move brought from another server as a new record of the same name on {@code serverId},
     * under the code it had there, started, then hands it to {@code landed}; anything failing on the way,
     * {@code attach} and {@code landed} too, takes the record back as a failed restore-to-new does, its code given up.
     *
     * AIDEV-NOTE: restore-to-new's own path, so a moved app lands exactly as a restored one; it differs in four
     * facts: the name stays, the code stays (adopted in the record's insert transaction, so the app never runs here
     * under another code), a host port held here refuses the landing instead of taking another number (the addresses
     * pointing at the old one would break), and no "restored from a backup" fact is written.
     *
     * @param staging the folder the archive's plaintext was opened in; the caller removes it
     * @param source   the controller identity of the server it comes from ({@link InstanceModel#MOVE_FROM})
     * @param leftover the id of what a move away left of the app in this server's trash, null for none
     * @param here     this server's name, as a refusal of its code says it
     * @param attach   what the record needs before its first start reads its environment: the databases it moved with
     * @throws Violations naming the refusal or the failure
     */
    public @NonNull Restored restoreMoved(BackupArchive.@NonNull Opened opened, @NonNull Path staging, int serverId,
                                          @NonNull String code, @NonNull String source, @Nullable Integer leftover,
                                          @NonNull String here, @NonNull Landed attach, @NonNull Landed landed) {
        return restoreOpened(new ArchivePayload(opened), staging, opened.manifest().instanceName(), serverId, null,
            null, null, null, new Arrival(code, source, attach, landed, leftover, here, null));
    }

    /**
     * {@link #restoreMoved} of a container that takes its image from an app that moved with it: it lands following
     * {@code imageApp}, the app landed here in the same move, under the code it had there.
     *
     * @param imageApp the landed app it takes its image from, still arriving
     * @throws Violations naming the refusal or the failure; the record is taken back then
     */
    public @NonNull Restored restoreMovedFollower(BackupArchive.@NonNull Opened opened, @NonNull Path staging,
                                                  int serverId, @NonNull String code, @NonNull String source,
                                                  @Nullable Integer leftover, @NonNull String here, int imageApp) {
        Landed none = instanceId -> {
        };
        return restoreOpened(new ArchivePayload(opened), staging, opened.manifest().instanceName(), serverId, null,
            null, null, null, new Arrival(code, source, none, none, leftover, here, imageApp));
    }

    /**
     * Takes back a moved app's record whose landing never finished (a restart in between): as a failed landing takes
     * it back, its code given up, and given back to the leftover it was taken from ({@link #lenderOf}).
     *
     * AIDEV-NOTE: a take-back that left something at the server keeps the record arriving, under its code, so the
     * next settle asks it again and never answers that nothing of the app is here while something could start.
     *
     * @return whether nothing of it stayed
     */
    public boolean abandonArrival(int instanceId) {
        RuntimeException unfinished = new IllegalStateException("the landing of a moved app never finished");
        String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(instanceId));
        MoveWork.Lent lender = code == null ? null : lenderOf(instanceId);
        boolean[] takenBack = {false};
        MoveWork.run(instanceId, () -> takenBack[0] = abandonRestore(instanceId, unfinished));
        if (takenBack[0]) {
            endArrival(instanceId, code, lender, unfinished);
        }
        return unfinished.getSuppressed().length == 0;
    }

    /**
     * Ends an arrival that never landed, after its record was taken back: the code and marks it held here given up
     * ({@link #forgetArrival}) and the code given back to the leftover it was taken from (MoveWork.giveBackCode),
     * which then holds it as it did before the landing; what fails here is added to {@code failure}, never put
     * in its place. Last, once the claim its take-back's destroy staged the trash under is let go, its record leaves
     * the trash for good: nobody put an app that never landed there.
     *
     * AIDEV-NOTE: a record that would not go is said and left in the trash, never added to {@code failure}: the
     * take-back is done, and an arrival kept "pending" for it would keep the databases it landed with too.
     *
     * @param code   the app's code, null when the record held none
     * @param lender the leftover the landing took the code from and how it held it, null for none
     */
    private void endArrival(int instanceId, @Nullable String code, MoveWork.@Nullable Lent lender,
                            @NonNull RuntimeException failure) {
        try {
            forgetArrival(instanceId);
            if (code != null && lender != null) {
                MoveWork.giveBackCode(InstanceModel.CODE, Models.get(InstanceModel.class), lender, code);
            }
        } catch (RuntimeException unended) {
            failure.addSuppressed(unended);
            Blast.log("MOVE: the arrival", instanceId, "that never landed was not ended cleanly");
        }
        this.instances.operations().afterRelease(instanceId, () -> {
            try {
                if (!InstancePurges.purgeTakenBack(instanceId)) {
                    Blast.log("MOVE: the record of an arrival that never landed was not in the trash -", instanceId);
                }
            } catch (RuntimeException kept) {
                Blast.log("MOVE: the record of an arrival that never landed stays in the trash -", instanceId,
                    HohenheimViolations.reasonOf(kept));
            }
        });
    }

    /**
     * Finds the leftover an unfinished landing took its code from: the one record a move away left of the arrival's
     * app in this server's trash that holds no code now.
     *
     * AIDEV-NOTE: found by the app's name: no column of the arrival names it, and core reads back only the record a
     * code's spelling named last (RecordCodes.keyOfCode), which is the arrival once it adopted the code. It is given
     * back as its earlier spelling, as a finished move away left it: whether it held it live (a give-up that never
     * ran, which the adopt repaired) is not kept past the landing's process. Two such leftovers of the name answer
     * none, and the code stays given up: a retry still lands, its adopt passing over an earlier spelling.
     *
     * @return it, holding the code as an earlier spelling; null unless exactly one such record is here
     */
    private static MoveWork.@Nullable Lent lenderOf(int arrivalId) {
        Model instances = Models.get(InstanceModel.class);
        Row arrival = instances.find().withTrashed().noCache().where(InstanceModel.ID.eq(arrivalId)).first();
        if (arrival == null) {
            return null;
        }
        List<String> keys = new ArrayList<>();
        for (Row left : instances.find().withTrashed().noCache()
                .where(InstanceModel.NAME.eq(arrival.get(InstanceModel.NAME)))
                .where(InstanceModel.MOVE_TO.isNotNull()).all()) {
            if (InstanceModel.SOFT_DELETE.isTrashed(left) && !left.get(InstanceModel.ID).equals(arrivalId)) {
                keys.add(String.valueOf((Object) left.get(InstanceModel.ID)));
            }
        }
        keys.removeAll(RecordCodes.codesUnjudged(InstanceModel.MODEL_ID, keys).keySet());
        return keys.size() == 1 ? new MoveWork.Lent(keys.getFirst(), false) : null;
    }

    /**
     * Gives up what a moved app's record that never landed held here: its code (the app runs on the server it came
     * from) and its arrival marks, so the record in the trash is no arrival a boot would take back again, nor one
     * that landed.
     */
    private static void forgetArrival(int instanceId) {
        Model instances = Models.get(InstanceModel.class);
        InstanceModel.CODE.forget(instances, instances.getResolvedDatasource(), List.of(String.valueOf(instanceId)));
        instances.find().withTrashed().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.MOVE_FROM, (Object) null).assign(InstanceModel.MOVED_FROM, (Object) null)
            .updateAll();
    }

    /**
     * The checks a move's landing here makes again once its archive is here ({@link #restoreMoved}), asked before
     * the app stops on its own server: the kind, the name, the host placement picks for it, its fixed host ports, its
     * folders' room and its runtime image.
     *
     * AIDEV-NOTE: the room of the app's container data is judged at the landing alone, where the archive says it;
     * before the stop only its folders' bytes are known to its server (InstanceVolumes.usedBytesAll).
     *
     * @param settings        the app's settings as its server stores them
     * @param runtimeImage    the runtime image it runs inside, as a backup names it; null for none
     * @return the host here it would land on
     * @throws Violations naming the first refusal
     */
    public static int requireMovable(@NonNull String kindId, @NonNull String name,
                                     @NonNull Map<String, Object> settings, boolean declaresVolumes, long folderBytes,
                                     @Nullable Map<String, Object> runtimeImage) {
        InstanceKindHandler kind = InstanceKinds.getHandler(kindId);
        if (kind == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown").withArg("kind", kindId));
        }
        if (Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(name)).count() > 0) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_name_taken")
                .withArg("name", name));
        }
        Map<String, Object> typed = InstanceKindFields.typedNumbers(InstanceModel.SETTINGS, kindId, settings);
        int serverId = InstancePlacement.chooseForBucket(InstanceQuota.creationBucket(),
            InstancePlacement.Workload.imported(kind, typed).declaring(declaresVolumes), null);
        // Judged as the landing judges it (restoreOpened): a pool this server's Incus lacks gives way to its default.
        typed = InstancePlacement.poolOnArrival(serverId, null, typed).settings();
        CopyIdentity ports = CopyIdentity.of(kind, typed, serverId);
        if (!ports.moved().isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_ports_held")
                .withArg("ports", String.join(", ", ports.moved())));
        }
        Microcopy refused = destinationRefusal(serverId, kind, typed, List.of(), declaresVolumes);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        RestoreCapacity.requireVolumeStorageForNew(serverId, kind, folderBytes);
        Row image = runtimeImage == null ? null
            : Models.get(RuntimeImageModel.class).findByName(String.valueOf(runtimeImage.get("name")));
        if (image != null && differs(runtimeImage, image)) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_runtime_image")
                .withArg("image", String.valueOf(runtimeImage.get("name"))));
        }
        return serverId;
    }

    /** @return the runtime image an app runs inside, as a backup's manifest names it; null for none */
    public static @Nullable Map<String, Object> runtimeImageOf(@NonNull Row app) {
        Integer imageId = app.get(InstanceModel.RUNTIME_IMAGE_ID);
        Row image = imageId == null ? null : Models.get(RuntimeImageModel.class).findById(imageId);
        return image == null ? null : runtimeIdentity(image);
    }

    /**
     * Restores a verified archive as a new record named {@code name}: everything checked before the record exists.
     *
     * @param backupId     the backup restored, null for a move
     * @param sourceServer the server here the backed-up record runs on; null when it is gone or elsewhere (a move)
     * @param sourceId     the record the backup was made of, null for a move
     * @param moved        a move's arrival, null for a restore
     */
    private @NonNull Restored restoreOpened(@NonNull Payload payload, @NonNull Path staging,
                                            @NonNull String name, @Nullable Object serverSpelling,
                                            @Nullable TenantRestore tenant, @Nullable Object backupId,
                                            @Nullable Integer sourceServer, @Nullable Integer sourceId,
                                            @Nullable Arrival moved) {
        BackupManifest manifest = payload.manifest();
        InstanceKindHandler restoredKind = InstanceKinds.getHandler(manifest.kind());
        if (restoredKind == null) {
            throw this.prerequisite.apply(Violations.ofField("kind", manifest.kind(),
                HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown").withArg("kind", manifest.kind())));
        }
        // Everything the archive names but this controller cannot honour lands in notRestored (see Restored).
        List<String> notRestored = new ArrayList<>();
        InstanceProfile profile = manifest.profile();
        if (profile == null) {
            notRestored.add("this backup carries a version " + manifest.version()
                + " manifest, which predates the template/variable/config-file"
                + " inventory: the restored instance has no template binding, no"
                + " variables and no config files, and its crash policy fell back to"
                + " " + InstanceModel.CRASH_NONE);
        }
        // A tenant's binding is judged first of all the archive's facts: before the host, capacity and runtime
        // image are asked about or bound, so a refused tenant learns nothing of them and leaves nothing behind.
        Integer templateId = localTemplateId(profile, notRestored);
        if (tenant != null && (templateId == null || templateId != tenant.templateId())) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_RESTORE_TEMPLATE_REQUIRED,
                "the backup's template " + templateId + " is not its instance's approved "
                    + tenant.templateId()).asFinalReport();
        }
        // A copy of a container that takes its image from an app would be a second container of that app: refused
        // in words before anything is made. Restore it onto the container itself (unchanged); an older manifest
        // names no app and restores as it always did.
        if (profile != null && profile.imageAppName() != null && (moved == null || moved.imageApp() == null)) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("restore_follows_app")
                .withArg("app", profile.imageAppName()));
        }
        Map<String, Object> settings = InstanceKindFields.typedNumbers(InstanceModel.SETTINGS, manifest.kind(),
            manifest.restoredSettings(InstanceModel.SETTINGS.resolveSchemaForSiblingValue(manifest.kind())));
        if (moved == null) {
            // A restore or a copy is a new app: the operator's sandbox allowance was the word on the one it came from.
            settings = ApplicationKind.withoutOperatorSettings(settings);
        }
        if (tenant != null && TenantWrites.operatorProcessLimit(manifest.kind(), settings, tenant.templateId())) {
            // The same for a process limit above the server's default: a tenant's new app starts at that default.
            settings = new LinkedHashMap<>(settings);
            notRestored.add("process limit " + settings.remove(InstanceKindFields.PROCESS_LIMIT) + ": only an"
                + " administrator gives an app one above its server's default, so this app has that default");
        }
        int serverId = serverSpelling != null
            ? HostModel.canonicalHostId(serverSpelling)
            : InstancePlacement.chooseForBucket(InstanceQuota.creationBucket(),
                InstancePlacement.Workload.imported(restoredKind, settings)
                    .declaring(manifest.landsFolders()), null);
        // A copy on another server whose Incus lacks the backup's pool lands on that server's default pool, said
        // in words; on its own server the pool stays required (InstancePlacement.poolOnArrival).
        InstancePlacement.Arrival arrival = InstancePlacement.poolOnArrival(serverId, sourceServer, settings);
        // A fixed host port the target host already holds (the original beside it) becomes one it picks.
        CopyIdentity ports = CopyIdentity.of(restoredKind, arrival.settings(), serverId);
        if (moved != null && !ports.moved().isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_ports_held")
                .withArg("ports", String.join(", ", ports.moved())));
        }
        Microcopy refused = destinationRefusal(serverId, restoredKind, ports.settings(), manifest.installMedia(),
            manifest.landsFolders());
        if (refused != null && tenant != null) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_RESTORE_HOST_REFUSED,
                "the source's host " + serverId + " cannot take the restore", refused).asFinalReport();
        }
        if (refused != null) {
            throw prerequisite(refused);
        }
        // The data disks count at their declared size: that is what each restored volume claims on the host, on
        // the pool the copy lands on.
        checkRestore(() -> {
            // A guest held whole counts at what it writes (BorgRestores.Opened#restoreBytes): its root lands there too.
            RestoreCapacity.require(serverId, GuestStoragePool.declaredIn(ports.settings()), Math.addExact(
                Math.addExact(manifest.totalVolumeBytes(), manifest.totalDiskBytes()), payload.guestBytes()));
            // Every payload a restore reads is sized: a tar by its file, a Borg archive's folders by Borg's own list.
            RestoreCapacity.requireVolumeStorageForNew(serverId, restoredKind, Objects.requireNonNull(
                manifest.totalHostVolumeBytes(), "a restore's folders are sized") + manifest.writeOnceBytes());
        });
        boolean application = InstanceKinds.isReleaseManaged(manifest.kind());
        Integer runtimeImageId = null;
        if (application) {
            requireApplicationInventory(manifest);
            checkRestore(() -> RestoreCapacity.require(serverId, Math.addExact(manifest.totalVolumeBytes(),
                manifest.application().payloads().stream().mapToLong(BackupManifest.PayloadEntry::size)
                    .reduce(0L, Math::addExact))));
            // An app built from its repository may run on no runtime image of the catalog (BackupManifest).
            runtimeImageId = manifest.application().runtimeImage() == null ? null
                : bindRuntimeImage(manifest.application().runtimeImage(), payload.trusted());
        } else if (manifest.application() != null) {
            throw new IllegalStateException("Application payload belongs to a non-application kind");
        } else if (manifest.profile() != null && manifest.profile().runtimeImage() != null) {
            // A workspace cannot exist without the runtime image it runs inside: re-bound by name, refused when
            // this controller's image of that name differs.
            runtimeImageId = bindRuntimeImage(manifest.profile().runtimeImage(), payload.trusted());
        }

        // -- create the NEW record (quota reserves in the save pipeline) ----
        // The columns beside name, kind, settings and host are set before the save (copyRecord's AIDEV-NOTE says why).
        Row record = copyRecord(name, manifest.kind(), ports, serverId, runtimeImageId, templateId, profile,
            tenant == null ? null : tenant.environmentId(), sourceId, notRestored);
        // A landing of its own, a move's arrival included, takes itself back by what it notes it makes
        // (LandingJournal), never by the ordinary destroy, which removes whatever holds its handle; an application's
        // restore keeps none.
        if (!application && LandingJournal.lands(
                InstanceService.runtimeFor(restoredKind, HostModel.nameOf(serverId)), manifest.payload())) {
            LandingJournal.begin(record);
        }
        MoveWork.Lent[] taken = {null};
        if (moved == null) {
            saveLanding(record);
        } else {
            // The code it had there, adopted in the insert's own transaction: no reader here ever sees the record
            // under another code, and it never starts under one (RecordCodeBehaviour.Allocated.adopt).
            MoveWork.marking();
            record.set(InstanceModel.MOVE_FROM, moved.source());
            // A follower that moved with its app takes its image from the app landed beside it.
            if (moved.imageApp() != null) {
                record.set(InstanceModel.IMAGE_APP_ID, moved.imageApp());
            }
            record.set(InstanceModel.MOVED_FROM, moved.source());
            // The reach its source gave it there, carried (OperatorTrustedWrites.landing keeps it at the insert).
            Map<String, Object> carried = manifest.moved();
            record.set(InstanceModel.TARGET_TRUSTED, carried != null
                && Boolean.TRUE.equals(carried.get(InstanceModel.TARGET_TRUSTED.getName())));
            Model instances = Models.get(InstanceModel.class);
            MoveWork.Coded apps = new MoveWork.Coded(InstanceModel.CODE, instances,
                InstanceModel.SOFT_DELETE::isTrashed,
                app -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_app")
                    .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
            instances.getResolvedDatasource().withTransaction(transaction -> {
                // Its settings environment is the app's own as it held it (SystemVariables).
                SystemVariables.judged(() -> instances.save(record));
                taken[0] = MoveWork.adoptCode(apps, record.get(InstanceModel.ID), moved.code(),
                    app -> app.get(InstanceModel.ID).equals(moved.leftover()), moved.here());
            });
        }
        int newId = record.get(InstanceModel.ID);
        // A move's landing is the arrival's own work: its first start, its sites and its take-back pass the
        // refusals of an arriving app (MoveWork).
        return MoveWork.supply(newId, () -> {
            try {
                // Before the variable and file writes, as the create funnel plants it: the creator owns the record
                // from the moment it exists. An operator's restore plants nothing (RecordOwners.creationOwnerSubjects).
                HohenheimAccess.grantCreatorManage(InstanceModel.MODEL_ID, newId, TenantWrites.acting());
                if (moved != null) {
                    moved.attach().landed(newId);
                }
                Restored restored = landRestore(backupId, manifest, payload, staging, profile, application, record,
                    newId, notRestored, ports.moved(), arrival.told(), moved == null, sourceId);
                if (moved != null) {
                    moved.landed().landed(newId);
                    // Landed: an ordinary app from here on, its destroy the ordinary one.
                    LandingJournal.end(newId);
                } else {
                    landed(newId);
                }
                return restored;
            } catch (RuntimeException failed) {
                if (moved != null && arrivalEnded(newId)) {
                    // Landed: its arrival ended in the landing's own transaction, so what failed after it is said as
                    // a finding on the landed app (AppMoveReceiver), never taken back.
                    LandingJournal.end(newId);
                    throw failed;
                }
                // What it made but could not take back keeps the arrival under its code, settled later
                // (abandonArrival): it never says nothing of the app is here while something could start.
                if (abandonRestore(newId, failed) && moved != null) {
                    endArrival(newId, moved.code(), taken[0], failed);
                }
                throw failed;
            }
        });
    }

    /** @return whether the record of a move's arrival here ended its arrival: its landing's transaction committed */
    private static boolean arrivalEnded(int instanceId) {
        Row arrival = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        return arrival != null && arrival.get(InstanceModel.MOVE_FROM) == null;
    }

    /**
     * Land a verified archive in the record {@link #restoreToNew} just created: its table rows, then the payload,
     * then the first start through the ordinary deploy; a new app that waits for a database (RestoreWaits) is made
     * whole and left stopped, never started and never taken back for not having started.
     *
     * @param backupId the backup restored, named by the restore's fact; null for a move
     * @param records  whether the restore's fact is written: a move writes its own
     * @param sourceId the app the backup was made of, null when unknown here
     * @throws Violations naming the failure; the caller takes the record back
     */
    private @NonNull Restored landRestore(@Nullable Object backupId, @NonNull BackupManifest manifest,
                                          @NonNull Payload payload, @NonNull Path staging,
                                          @Nullable InstanceProfile profile, boolean application, @NonNull Row record,
                                          int newId, @NonNull List<String> notRestored,
                                          @NonNull List<String> movedPorts, @Nullable Microcopy poolMoved,
                                          boolean records, @Nullable Integer sourceId) {
        // The table-backed rows the settings map cannot carry, BEFORE resolve():
        // variable values substitute into the spec's command and environment, so a
        // spec resolved without them is a spec for a different workload. The host volumes
        // are declared here for the same reason: the spec binds what the record declares.
        restoreVariables(newId, profile);
        restoreFiles(newId, profile, notRestored);
        // A restore never attaches a database: a new app whose source used one, or one of whose own variables names
        // one, is made and waits for a person's deploy (RB2). A move lands with its databases attached (attach).
        Row backupRow = records && backupId != null ? Models.get(InstanceBackupModel.class).findById(backupId) : null;
        RestoreWaits.Waits waits = backupRow == null ? null
            : RestoreWaits.judge(backupRow, sourceId, newId,
                application ? ApplicationReleases.CarriedImage.of(manifest) : null);
        boolean holds = waits != null && waits.holds();
        if (holds) {
            // An older backup's folders ride through the program (manifest volumes) and land only through its start.
            if (application && !manifest.volumes().isEmpty()) {
                throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("restore_waits_old_folders")
                    .withArg("name", manifest.instanceName()));
            }
            // Marked before anything of it could start: from here only a person's deploy starts it.
            RestoreWaits.begin(newId, waits);
        }
        // Each folder lands on the area its source's lies on, when that is still there and fits it; with the source's
        // rows gone or on another server, on the area of the name the manifest carries (declareLanded).
        Map<String, Row> sourceFolders = new HashMap<>();
        if (sourceId != null) {
            InstanceVolumes.declaredFor(sourceId).forEach(folder -> sourceFolders.put(
                folder.get(InstanceVolumeModel.NAME), folder));
        }
        List<Microcopy> placed = new ArrayList<>();
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            BackupManifest.VolumeDeclaration declared = volume.declaration();
            InstanceVolumes.Landed landed = InstanceVolumes.declareLanded(newId, declared.name(),
                declared.containerPath(), declared.quotaBytes(), declared.exclusive(), declared.inPlace(), true,
                sourceFolders.get(declared.name()), declared.area(), false);
            InstanceVolumes.markManaged(landed.row(), declared.managed());
            placed.add(landed.said());
        }
        // A folder that was not kept comes back declared and empty: the backup holds none of its files.
        for (BackupManifest.VolumeDeclaration declared : manifest.notKept()) {
            InstanceVolumes.Landed landed = InstanceVolumes.declareLanded(newId, declared.name(),
                declared.containerPath(), declared.quotaBytes(), declared.exclusive(), declared.inPlace(), false,
                sourceFolders.get(declared.name()), declared.area(), false);
            InstanceVolumes.markManaged(landed.row(), declared.managed());
            placed.add(landed.said());
        }
        for (BackupManifest.WriteOnceEntry entry : manifest.writeOnce()) {
            BackupManifest.VolumeDeclaration declared = entry.declaration();
            InstanceVolumes.Landed landed = InstanceVolumes.declareLanded(newId, declared.name(),
                declared.containerPath(), declared.quotaBytes(), declared.exclusive(), declared.inPlace(), true,
                sourceFolders.get(declared.name()), declared.area(), true);
            InstanceVolumes.markManaged(landed.row(), declared.managed());
            declared.inside().mark(landed.row());
            placed.add(landed.said());
        }
        if (!manifest.writeOnce().isEmpty()) {
            // Their files before its start, beside nothing of the app's yet.
            List<String> filled;
            try (WriteOnceFolders.Held lists = WriteOnceFolders.require(manifest, backupId == null ? null
                    : Models.get(InstanceBackupModel.class).findById(backupId), null)) {
                lists.fillNew(newId);
                filled = lists.names();
            } catch (IOException unread) {
                throw HohenheimViolations.instanceRefusal("instance_restore_failed", record, unread);
            }
            Integer runsAs = application ? ApplicationKind.runUserOf(record) : null;
            if (runsAs != null) {
                InstanceVolumes.renumberAll(newId, HostModel.nameOf(record.get(InstanceModel.HOST_ID)), filled, runsAs);
            }
            InstanceVolumes.markFilled(newId, filled);
        }
        // A container backed up while its volumes were named volumes lands on host folders: its daemon tars are
        // unpacked into them through the container (restorePayload), as the named volumes once were.
        ContainerVolumeMoves.declareRestored(record);
        if (application) {
            try {
                requireRematerialized(profile, newId);
                // Its kept folders a backup of this build carries as host volumes are declared above already.
                Set<String> declaredAbove = new HashSet<>();
                manifest.hostVolumes().forEach(volume -> declaredAbove.add(volume.declaration().name()));
                for (BackupManifest.VolumeDeclaration volume : manifest.application().declarations()) {
                    if (!declaredAbove.contains(volume.name())) {
                        InstanceVolumes.Landed landed = InstanceVolumes.declareLanded(newId, volume.name(),
                            volume.containerPath(), volume.quotaBytes(), volume.exclusive(), volume.inPlace(), true,
                            sourceFolders.get(volume.name()), volume.area(), false);
                        InstanceVolumes.markManaged(landed.row(), volume.managed());
                        placed.add(landed.said());
                    }
                }
                Map<String, Path> applicationFiles = payload.application(staging.resolve("application"));
                BackupManifest.PayloadEntry artifact = manifest.application().artifact();
                if (artifact != null) {
                    ArtifactDeploys.restoreSource(newId, applicationFiles.get(artifact.file()));
                } else if (records) {
                    // Only a move carries an app built from its repository: a backup of one is refused.
                    throw new IOException("Only a move lands an application built from its repository");
                }
                int serverId = record.get(InstanceModel.HOST_ID);
                DockerClient docker = new HostService().clientFor(serverId);
                this.instances.leases().requireFence(serverId);
                docker.loadImage(applicationFiles.get(manifest.application().image().file()));
                if (!manifest.imageId().equals(docker.inspectImage(manifest.imageId()).get("Id"))) {
                    throw new IOException("Imported runtime image identity does not match backup");
                }
                // Its kept folders land on its server with their owners, modes and ACLs before its first start, each
                // a first use already (a backup of an older build carries them through the daemon instead, below).
                Set<String> folders = payload.landFolders(newId, HostModel.nameOf(serverId), null,
                    staging.resolve("host-volumes"));
                // An app that runs as its own user runs as another number here than the one its files were backed up
                // under: what that user owned becomes this one's, every other owner stays as archived.
                Integer runUser = ApplicationKind.runUserOf(record);
                if (runUser != null) {
                    InstanceVolumes.renumberAll(newId, HostModel.nameOf(serverId), folders, runUser);
                }
                InstanceVolumes.markFilled(newId, folders);
                Map<String, Path> tars = payload.volumes(staging.resolve("volumes"));
                Map<String, String> declared = applicationVolumes(newId);
                Set<String> carried = new HashSet<>(tars.keySet());
                carried.addAll(folders);
                if (!declared.keySet().equals(carried)) {
                    throw new IOException("Restored application volume inventory differs from backup");
                }
                if (!holds) {
                    ApplicationReleases.restore(newId, ApplicationReleases.CarriedImage.of(manifest),
                        manifest.application().commit(),
                        candidate -> {
                            if (!tars.isEmpty()) {
                                InstanceSnapshots.requireSupport(candidate).restoreVolumes(candidate.spec(), declared,
                                    tars);
                            }
                        });
                }
                Restored restored = new Restored(newId, List.copyOf(notRestored), movedPorts, poolMoved,
                    foldersLeft(manifest), said(placed));
                if (records) {
                    recordRestore(newId, backupId, restored);
                }
                return restored;
            } catch (IOException | RuntimeException error) {
                // Said and logged before the caller takes the new app back, its releases and their output with it.
                Blast.log("BACKUP: the restore as new application", newId, "failed -",
                    ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, newId, error));
                Violations refused = HohenheimViolations.instanceRefusal("instance_restore_failed", record, error);
                refused.initCause(error);
                throw refused;
            }
        }

        // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why).
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(newId);
        Resolved resolved = this.instances.resolve(newId);
        resolved.requireImage();
        try {
            // A new record has nothing running: the window restores into it, and a
            // failure holds it in error (a named refusal like backup_payload_mismatch
            // included) until the caller takes it back, while success starts it through the ordinary deploy funnel.
            InstanceMaintenanceWindow.run(this.instances, resolved,
                new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, false,
                    InstanceModel.STATUS_STOPPED, !holds,
                    InstanceMaintenanceWindow.Failure.HOLD_ERROR),
                () -> restorePayload(profile, newId, manifest, resolved, credentials, payload, staging, notRestored));
        } catch (IOException error) {
            throw HohenheimViolations.instanceRefusal("instance_restore_failed", record, error);
        }
        Restored restored = new Restored(newId, List.copyOf(notRestored), movedPorts, poolMoved,
            foldersLeft(manifest), said(placed));
        if (records) {
            recordRestore(newId, backupId, restored);
        }
        Blast.log("BACKUP: restored", backupId == null ? "a moved app" : "backup " + backupId,
            "to NEW instance", newId, restored.complete()
                ? "(complete)" : "- NOT restored: " + restored.describeLosses());
        return restored;
    }

    /** @return the words among {@code placed}, none for a folder that went where its source's was */
    private static @NonNull List<Microcopy> said(@NonNull List<Microcopy> placed) {
        return placed.stream().filter(Objects::nonNull).toList();
    }

    /** @return the server of the record a backup was made of, null when that record is gone */
    private static @Nullable Integer sourceServerOf(@NonNull Row backup) {
        Integer instanceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        Row source = instanceId == null ? null : Models.get(InstanceModel.class).findById(instanceId);
        return source == null ? null : source.get(InstanceModel.HOST_ID);
    }

    /**
     * Saves the new record of a restore or a copy, marked landing until {@link #landed}: a restart in between finds
     * it and takes it back whole ({@link #takeBackUnlanded}).
     */
    static void saveLanding(@NonNull Row record) {
        record.set(InstanceModel.LANDING, true);
        // A restore or copy lands the settings environment its source held as its own, a name Hohenheim hands out
        // included (SystemVariables): it is no new authored write.
        SystemVariables.judged(() -> Models.get(InstanceModel.class).save(record));
    }

    /** Ends {@link #saveLanding}'s mark and a copy's journal: a restart finds an app from here on, never a half one. */
    static void landed(int newId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(newId))
            .assign(InstanceModel.LANDING, false).updateAll();
        LandingJournal.end(newId);
    }

    /**
     * Takes back a new app a restart of Hohenheim cut off before it landed ({@link #saveLanding}): its record, its
     * workload and every volume and folder made for it, as a failed restore or copy is; nobody asked to keep an app
     * that never finished. The caller holds the record.
     *
     * @return whether all of it was taken back; a take-back that failed leaves the record held in error by its
     *         destroy, which says why, and the next boot tries again
     */
    boolean takeBackUnlanded(int newId) {
        RuntimeException interrupted = new IllegalStateException("a restart of Hohenheim cut off the making of app "
            + newId);
        abandonRestore(newId, interrupted);
        if (interrupted.getSuppressed().length > 0) {
            Blast.log("BACKUP: could not take back the app", newId, "a restart cut off before it landed");
            return false;
        }
        Blast.log("BACKUP: took back the app", newId, "a restart cut off before it landed");
        return true;
    }

    /**
     * Take back what a failed restore-to-new or copy made: by its journal when it keeps one (LandingJournal), else
     * through the ordinary destroy (the workload, the volumes its device rows name); its folders and its record (its
     * quota reservation with it) either way.
     *
     * AIDEV-NOTE: decided in round r2p: a failed restore leaves nothing behind. The record it made never ran, so held
     * in error it only offered Restart over a workload that was never whole; the refusal the restore answers with is
     * what says what went wrong. Only when the destroy itself fails (an unreachable daemon) does the record stay, held
     * in error by that destroy, its failure attached to the restore's.
     *
     * @return whether all of it was taken back; false when the record stays, its failure added to {@code failure}
     */
    boolean abandonRestore(int newId, @NonNull RuntimeException failure) {
        Row record = Models.get(InstanceModel.class).findById(newId);
        try {
            // A fetch a restart cut off goes on without its process (a Borg extract into the new app's folder): it is
            // ended before its folders go, so nothing writes them while they are removed.
            if (record != null && !BorgHelper.endRestores(HostModel.nameOf(record.get(InstanceModel.HOST_ID)),
                    newId)) {
                throw new IllegalStateException("a fetch into the folders of app " + newId + " could not be ended");
            }
            this.instances.destroy(newId);
            // An ordinary destroy keeps host volumes (a soft-deleted record's data survives it); these were made by
            // this restore alone, so they go with it.
            if (record != null && InstanceVolumes.declaresAny(newId)) {
                InstanceVolumes.destroyAll(newId, HostModel.nameOf(record.get(InstanceModel.HOST_ID)));
            }
            // After the destroy, never before: the destroy asks for a capability the creator's manage implies. When
            // the destroy fails the record stays, held in error and charged to its creator, who keeps the grant that
            // lets them see it and delete it.
            HohenheimAccess.revokeCreatorManage(InstanceModel.MODEL_ID, newId, TenantWrites.acting());
        } catch (RuntimeException cleanupFailed) {
            failure.addSuppressed(cleanupFailed);
            Blast.log("BACKUP: could not take back the record of a failed restore", newId);
            return false;
        }
        return true;
    }

    /** @return the refusal of a backup that could not be read whole: its own fault, or this server's staging's */
    private static @NonNull Violations unreadableBackup(@NonNull IOException failed) {
        Violations refused = failed instanceof BackupArchive.NotWritten unwritten
            ? Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_restore_staging_unwritable")
                .withArg("reason", String.valueOf(unwritten.getMessage())))
            : Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_corrupt")
            .withArg("reason", failed instanceof BackupStorages.Failure storage
                ? storage.words() : HohenheimMicrocopy.VIOLATIONS.of("backup_read_check")));
        refused.initCause(failed);
        return refused;
    }

    /** @throws IOException when the artifact read is not the one the backup recorded */
    private static void requireRecordedSha(@NonNull Row backup, @NonNull String actualSha) throws IOException {
        String recordedSha = backup.get(InstanceBackupModel.SHA256);
        if (recordedSha != null && !recordedSha.equals(actualSha)) {
            throw new IOException("Retrieved artifact does not match the recorded"
                + " sha256 (recorded " + recordedSha + ", retrieved " + actualSha
                + "). The backup is corrupt and is refused whole -- nothing was"
                + " restored from it");
        }
    }

    /**
     * Reads the backup's artifact ONCE, checking all of it as it streams (its sha256, its tag, its manifest and every
     * payload's checksum), and holds it for a second read: a stored file of this server held open where it lies
     * (BackupArchive.pinInPlace), any other copied ENCRYPTED into {@code staging} as it arrives. A restore then fills
     * its folders and takes its files from that second read (BackupArchive.Pinned#cursor), never from a plaintext
     * archive or a folder's tar on a disk.
     *
     * AIDEV-NOTE: why pinned: the second read hands each folder's tar to tar before the first GCM message's tag (up
     * to 64 GiB) is verified, and that tar runs as root on the folder's host with nothing confining its writes to the
     * fresh folder (ShellVolumeOperations.restore; install-host.sh's volume-write arm, whose confined form drops only
     * CAP_MKNOD), so only GNU tar's own name checks would stand between a forged member and the host. Read from a
     * copy only this server writes, or from one handle on the stored file (a storage replaces a file by renaming
     * another over it, which an open handle never sees), the second read releases exactly the bytes the first one
     * authenticated whole. Staging's room is judged first (requirePinnedRoom).
     *
     * @param keepDir where the entries a restore takes whole as files are kept (BackupArchive.verifyStream), null
     *                for none
     * @return the pinned archive, its caller's to close
     * @throws IOException naming why the backup cannot be trusted, or a BackupArchive.NotWritten for a staging this
     *                     server cannot write; nothing of it is left in staging
     */
    private static BackupArchive.@NonNull Pinned pinVerified(@NonNull Row backup, @NonNull StorageAdapter target,
                                                            @NonNull Path staging, @Nullable Path keepDir)
            throws IOException {
        String key = backup.get(InstanceBackupModel.REMOTE_KEY);
        Optional<Path> lies = BackupStorages.localFile(target, key);
        Path copy = pinnedCopyIn(staging);
        BackupArchive.Pinned verified = null;
        boolean pinned = false;
        try {
            if (lies.isPresent()) {
                verified = BackupArchive.pinInPlace(lies.get(), key, BackupKeys.of(keyring()),
                    BackupCipher.Segments.STANDARD, keepDir);
            } else {
                try {
                    Files.createDirectories(staging);
                } catch (IOException failed) {
                    throw new BackupArchive.NotWritten(staging, failed);
                }
                try (InputStream stored = BackupStorages.open(target, key)) {
                    verified = BackupArchive.pin(stored, key, BackupKeys.of(keyring()), copy, keepDir);
                }
            }
            requireRecordedSha(backup, verified.sha256());
            pinned = true;
            return verified;
        } finally {
            if (!pinned) {
                if (verified != null) {
                    verified.close();
                }
                FileTrees.deleteQuietly(copy);
                if (keepDir != null) {
                    FileTrees.deleteQuietly(keepDir);
                }
            }
        }
    }

    /** @return where {@link #pinVerified} copies an archive that is no file of this server */
    private static @NonNull Path pinnedCopyIn(@NonNull Path staging) {
        return staging.resolve("archive.hib");
    }

    /** @return the filler of folders from a pinned archive's second read, each entry given to {@code ownerUid} */
    private static InstanceVolumes.@NonNull Filler streamedFiller(BackupArchive.@NonNull Cursor cursor,
                                                                 @NonNull Map<String, String> entryOf,
                                                                 @Nullable Integer ownerUid, boolean confined) {
        return (name, hostPath, onArea) -> {
            try {
                cursor.fill(Objects.requireNonNull(entryOf.get(name), "an archive entry of each named folder"),
                    entry -> onArea.restore(hostPath, entry, ownerUid, confined));
            } catch (IOException unreadable) {
                throw unreadableBackup(unreadable);
            }
        };
    }

    /** @throws Violations {@code backup_corrupt} when the second read is not the one the check passed */
    private static void judged(BackupArchive.@NonNull Cursor cursor) {
        try {
            cursor.judge();
        } catch (IOException differs) {
            throw unreadableBackup(differs);
        }
    }

    /**
     * Restore a complete backup ONTO the instance it was taken from: the archive checked first as it streams from its
     * target ({@code checked} runs once it held), then a fresh backup of the instance taken, then its volumes replaced
     * with the archive's (InstanceSnapshots.replaceVolumes, or replaceMachine for a whole-machine export).
     * AIDEV-NOTE: DATA only, as a snapshot restore is: settings, variables and config files stay as they are now, and
     * the confirmation says so. A backup of an application puts back its kept folders and the folders the app owns
     * ({@link #restoreFoldersInPlace}), never its program or its databases, and one carrying none of them is refused
     * with BACKUP_RESTORE_IN_PLACE_UNSUPPORTED (restore-to-new is its way back). A whole-machine export replaces the
     * machine
     * and the data disks it carries, keeping its record, its handle and its definition, MAC and address included, its
     * way back a
     * daemon-side snapshot of each. The fresh backup is taken under the same claim of
     * the instance as the restore, so nothing is written between the two.
     *
     * @return the backup taken just before the restore, and whether a start proved the restored data
     * @throws DomainRefusal BACKUP_SOURCE_GONE, BACKUP_RESTORE_IN_PLACE_UNSUPPORTED or INSTANCE_NOT_PERMITTED
     * @throws Violations naming the verification, pre-restore backup or restore failure
     */
    public @NonNull InPlace restoreInPlace(int backupId, @NonNull Runnable checked) {
        return restoreInPlace(backupId, null, checked);
    }

    /**
     * {@link #restoreInPlace(int, Runnable)} of one kept folder alone, the other folders left as they are; null for
     * every folder.
     *
     * @throws Violations {@code backup_restore_folder_unknown} for a folder the backup keeps none of by that name;
     *                    {@code backup_restore_machine_whole} for any folder of a machine, whose backup restores whole
     */
    public @NonNull InPlace restoreInPlace(int backupId, @Nullable String folder, @NonNull Runnable checked) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        if (backup == null || !InstanceBackupModel.isRestorable(backup)) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_not_restorable")
                .withArg("id", backupId));
        }
        Integer instanceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        if (instanceId == null) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_SOURCE_GONE,
                "backup " + backupId + " names no instance").asFinalReport();
        }
        // Replacing the instance's data ends what it holds now, and the fresh backup taken first is a backup: the
        // destroy authority and BACKUPS, asked before anything of the instance or the target is read. A trashed
        // instance answers this refusal too.
        HohenheimAccess.requireDestroyPermitted(instanceId);
        HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.BACKUPS);
        if (Models.get(InstanceModel.class).findById(instanceId) == null) {
            throw new DomainRefusal(HohenheimRefusalReason.BACKUP_SOURCE_GONE,
                "backup " + backupId + " names instance " + instanceId + ", which is gone").asFinalReport();
        }
        // A Borg repository keeps no files under keys: its archive is read where it lies (BorgRestores).
        StorageAdapter target = BorgRestores.inRepository(backup) ? null
            : BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID));
        return this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
            () -> restoreInPlaceLocked(backup, instanceId, target, folder, checked));
    }

    /**
     * Whether a backup can be restored in place, read from its non-sensitive summary as the offer asks it: a payload
     * of a kind that is no application, a volume-lane one or a whole machine, or an application's that carries its
     * kept folders as host volumes or the folders it owns, which alone are put back. {@link #restoreInPlace} asks the
     * same of the opened archive; the host volumes it carries are replaced where their declarations still mount them.
     */
    public static boolean restorableInPlace(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        String kindId = Texts.stringOrNull(summary.get("kind"));
        return kindId != null && InstanceKinds.getHandler(kindId) != null
            && (!InstanceKinds.isReleaseManaged(kindId) || !InstanceBackupModel.foldersOf(backup).isEmpty()
                || !InstanceBackupModel.hostVolumesOf(backup).isEmpty()
                || !InstanceBackupModel.writeOnceOf(backup).isEmpty());
    }

    /** @return the words naming the folders a backup carries that a restore as a new app does not make, null for none */
    private static @Nullable Microcopy foldersLeft(@NonNull BackupManifest manifest) {
        if (manifest.folders().isEmpty()) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_new_folders_left").withArg("folders",
            String.join(", ", manifest.folders().stream().map(BackupManifest.FolderEntry::name).toList()));
    }

    /**
     * What a backup holding a guest whole holds, as its read, its page and its Backups tab row say it: a guest, its
     * data disks and, for a machine, whether its firmware variables and TPM state are inside.
     *
     * AIDEV-NOTE: drawn without the archive's list (a row among many costs no repository read), so it names a kind only
     * where the row establishes it ({@link BorgBackupTree#establishedGuest}): a found archive's claimed container may be
     * overturned by the list the Files tab judges by, so it is said only as a guest held whole, never as a container.
     *
     * @return null for a backup of an app's folders, and for a found backup of Docker volumes (its names are its
     *         manifest's, untrusted)
     */
    public static @Nullable Microcopy heldWords(@NonNull Row backup) {
        if (!BorgBackupTree.claimsGuest(backup)) {
            return volumesHeld(backup);
        }
        String established = BorgBackupTree.establishedGuest(backup);
        boolean machine = BackupManifest.GuestEntry.TYPE_MACHINE.equals(established);
        Microcopy held = HohenheimMicrocopy.INSTANCE_BACKUP.of(machine ? "backup_holds_machine"
            : BackupManifest.GuestEntry.TYPE_CONTAINER.equals(established) ? "backup_holds_container"
            : "backup_holds_guest");
        List<String> disks = InstanceBackupModel.dataDisksOf(backup);
        if (!disks.isEmpty()) {
            held = HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_holds_disks").withArg("held", held)
                .withArg("count", disks.size()).withArg("disks", String.join(", ", disks));
        }
        // A machine's backup written before its state files were noted says nothing of them, never "none".
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        if (machine && summary.get(InstanceBackupModel.SUMMARY_GUEST_STATE) instanceof List<?> state) {
            boolean firmware = state.contains(NativeSnapshotSupport.FIRMWARE_VARIABLES);
            boolean tpm = state.stream().anyMatch(file -> !NativeSnapshotSupport.FIRMWARE_VARIABLES.equals(file));
            String key = firmware ? (tpm ? "backup_holds_state" : "backup_holds_firmware")
                : tpm ? null : "backup_holds_no_state";
            if (key != null) {
                held = HohenheimMicrocopy.INSTANCE_BACKUP.of(key).withArg("held", held);
            }
        }
        return held;
    }

    /**
     * The restore step of a run putting a guest held whole back, named by what its backup holds (FO144 5b's named
     * steps), as a new guest or over the one it came from.
     *
     * AIDEV-NOTE: it names the restore's act, not the archive's list: a restore makes the kind its manifest names
     * (the row's claim is that manifest's), so the claim is what it goes by, unlike {@link #heldWords}.
     *
     * @return null for a backup of anything but a guest of a kind the words name, which keeps the declared step
     */
    public static @Nullable Microcopy guestRestoreStepOf(@NonNull Row backup, boolean inPlace) {
        Object type = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_GUEST);
        boolean machine = BackupManifest.GuestEntry.TYPE_MACHINE.equals(type);
        if (!machine && !BackupManifest.GuestEntry.TYPE_CONTAINER.equals(type)) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of(machine
            ? (inPlace ? "restore_in_place_step_machine" : "restore_new_step_machine")
            : (inPlace ? "restore_in_place_step_container" : "restore_new_step_container"));
    }

    /**
     * The restore step of a run putting a backup back over the app it came from: a guest's held whole
     * ({@link #guestRestoreStepOf}), or Docker volumes, which are filled beside the app and swapped while it stands
     * stopped.
     *
     * @return null for a backup of anything else, which keeps the declared step
     */
    public static @Nullable Microcopy inPlaceStepOf(@NonNull Row backup) {
        return holdsDockerVolumes(backup) ? HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_step_volumes")
            : guestRestoreStepOf(backup, true);
    }

    /** @return whether a backup's row says its payload is an app's Docker volumes in a Borg archive */
    private static boolean holdsDockerVolumes(@NonNull Row backup) {
        return BackupManifest.PAYLOAD_BORG_VOLUMES.equals(RawValues.map((Object) backup.get(
            InstanceBackupModel.SUMMARY)).get(BackupManifest.PAYLOAD_KEY));
    }

    /**
     * What a restore of an application's backup into a new app brings and what it does not, said before the choice:
     * its confirmation's body and the backup's read.
     *
     * @return null for a backup of another kind
     */
    public static @Nullable Microcopy restoreToNewWords(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        String kindId = Texts.stringOrNull(summary.get("kind"));
        if (kindId == null || !InstanceKinds.isReleaseManaged(kindId)) {
            return null;
        }
        String name = String.valueOf(summary.get("name"));
        Integer sourceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        Instant taken = backup.get(InstanceBackupModel.STARTED_AT);
        // The databases its summary noted, else the ones the app it came from uses (a backup of an older build).
        List<InstanceBackupModel.UsedDatabase> noted = InstanceBackupModel.databasesOf(backup);
        List<Microcopy> each = new ArrayList<>();
        if (noted != null) {
            noted.forEach(used -> each.add(ApplicationFolderRestore.databaseWord(used.id(), used.name(), taken)));
        } else if (sourceId != null) {
            each.addAll(ApplicationFolderRestore.databaseWords(sourceId, taken));
        }
        Microcopy databases;
        if (noted == null && sourceId == null) {
            databases = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_databases_unknown").withArg("name", name);
        } else {
            databases = each.isEmpty() ? HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_no_database")
                : HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_databases").withArg("name", name)
                    .withArg("count", each.size()).withArg("each", Microcopy.list(each));
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_app").withArg("at", InstanceBackupModel.title(backup))
            .withArg("name", name).withArg("kept", keptWords(backup, summary))
            .withArg("not_kept", ApplicationFolderRestore.listOrNone(InstanceBackupModel.notKeptOf(backup)))
            .withArg("shared", ApplicationFolderRestore.listOrNone(InstanceBackupModel.foldersOf(backup)))
            .withArg("databases", databases)
            // A backup no row of this Hohenheim made runs the program it holds: said before the choice.
            .withArg("found", Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_FOUND))
                ? HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_found") : Microcopy.literal(""));
    }

    /**
     * What a restore in place of an application's backup carrying its kept folders, or of a backup of an app's Docker
     * volumes, puts back and what it does not, said before the choice: its confirmation's body and the backup's read.
     *
     * AIDEV-NOTE: a folder whose files never change is only added to (WriteOnceFolders.Held.putBack), while the app runs:
     * it is said apart from the folders swapped, whose present files are kept as a snapshot first.
     *
     * @return null for a backup of another kind, or one of an application carrying no kept folder it lays in place
     */
    public static @Nullable Microcopy restoreInPlaceWords(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        String kindId = Texts.stringOrNull(summary.get("kind"));
        List<String> kept = InstanceBackupModel.hostVolumesOf(backup);
        Integer sourceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        if (holdsDockerVolumes(backup) && sourceId != null) {
            // The app stands stopped while its volumes are swapped, as it does while they are sent (borg_volumes_stop).
            return HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_volumes")
                .withArg("name", String.valueOf(summary.get("name"))).withArg("at", InstanceBackupModel.title(backup));
        }
        List<String> neverChanging = InstanceBackupModel.writeOnceNamesOf(backup);
        if (kindId == null || !InstanceKinds.isReleaseManaged(kindId) || kept.isEmpty() && neverChanging.isEmpty()
                || sourceId == null) {
            return null;
        }
        List<String> owned = InstanceBackupModel.foldersOf(backup);
        List<Microcopy> each = ApplicationFolderRestore.databaseWords(sourceId,
            backup.get(InstanceBackupModel.STARTED_AT));
        return HohenheimMicrocopy.INSTANCE_BACKUP.of(kept.isEmpty() ? "restore_in_place_app_added_to"
                : "restore_in_place_app")
            .withArg("never_changing", neverChanging.isEmpty() ? Microcopy.literal("")
                : HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_never_changing")
                    .withArg("folders", String.join(", ", neverChanging)))
            .withArg("name", String.valueOf(summary.get("name"))).withArg("kept", String.join(", ", kept))
            .withArg("at", InstanceBackupModel.title(backup))
            .withArg("shared", owned.isEmpty() ? Microcopy.literal("")
                : HohenheimMicrocopy.INSTANCE_BACKUP.of(kept.isEmpty() ? "restore_in_place_owned_alone"
                    : "restore_in_place_app_shared")
                    .withArg("folders", String.join(", ", owned)))
            .withArg("not_kept", ApplicationFolderRestore.listOrNone(InstanceBackupModel.notKeptOf(backup)))
            .withArg("databases", each.isEmpty() ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_no_database")
                : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("app_restore_databases").withArg("count", each.size())
                    .withArg("each", Microcopy.list(each)));
    }

    /**
     * @return the kept folders a backup carries, by name, those whose files never change last; a backup of an older build, which names none in its
     *         summary, by their number
     */
    private static @NonNull Microcopy keptWords(@NonNull Row backup, @NonNull Map<String, Object> summary) {
        List<String> kept = new ArrayList<>(InstanceBackupModel.hostVolumesOf(backup));
        kept.addAll(InstanceBackupModel.writeOnceNamesOf(backup));
        if (!kept.isEmpty()) {
            return Microcopy.literal(String.join(", ", kept));
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new_kept_count").withArg("count",
            summary.get("volume_count") instanceof Number count ? count.intValue() : 0);
    }

    /**
     * {@link #restoreInPlace}'s body; the caller holds the instance's operation lock.
     *
     * AIDEV-NOTE: a Borg backup's folders are fetched BESIDE the app's (InstanceVolumes.unpackBeside, filled by
     * BorgRestores.filler) after the fresh backup and while the app runs; only once every one stands fetched and
     * read back are they put back as a snapshot's copies are (InstanceSnapshots.replaceVolumes' host snapshots), so a
     * failed or killed fetch, a full disk or a restart before then leaves the app as it was, and the boot settle ends
     * the fetch and removes what it made (InstanceVolumes.removeUnpacked). An archive's folders are fetched the same
     * way from a second read of the pinned archive (pinVerified), its daemon volumes' tars and a machine's export and
     * disks written to staging from that same read, and nothing is put back before that read was judged whole.
     *
     * @param target the storage the archive is read from, null for a Borg repository
     * @param folder the one kept folder put back, null for all
     */
    private @NonNull InPlace restoreInPlaceLocked(@NonNull Row backup, int instanceId,
                                                  @Nullable StorageAdapter target, @Nullable String folder,
                                                  @NonNull Runnable checked) {
        int backupId = backup.get(InstanceBackupModel.ID);
        // An application owns no container of its own to resolve: only its folders are put back, its serving release
        // read for the room its backup taken first needs.
        Row stored = requireRow(instanceId);
        if (InstanceKinds.isReleaseManaged(stored.get(InstanceModel.KIND))) {
            InstanceOperationGuard.requireOperable(stored);
            return restoreFoldersInPlace(backup, stored, target, folder, checked);
        }
        Resolved resolved = this.instances.resolve(instanceId);
        InstanceOperationGuard.requireOperable(resolved.row());
        String kind = resolved.row().get(InstanceModel.KIND);
        NativeSnapshotSupport machine = resolved.runtime() instanceof NativeSnapshotSupport lane ? lane : null;
        // A machine's backup restores whole (its export, disks and folders are one moment): one folder alone is
        // refused before its archive is read and before the fresh backup stops anything.
        if (machine != null && folder != null) {
            throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_restore_machine_whole")
                .withArg("folder", folder));
        }
        String serverName = HostModel.nameOf(resolved.serverId());
        // Refused before the fresh backup where its folders' storage cannot put one back keeping its other snapshots.
        InstanceVolumes.requireRestorableInPlace(resolved.row(), serverName);
        Path staging = restoreStaging(backup, target, RESTORE_IN_PLACE_STAGING_PREFIX, UtcStamp.now());
        BackupArchive.Pinned pinned = null;
        WriteOnceFolders.Held lists = null;
        try {
            VolumeSnapshotSupport support = machine == null ? InstanceSnapshots.requireSupport(resolved) : null;
            Map<String, String> volumes = machine == null ? InstanceSnapshots.logicalVolumes(resolved) : Map.of();
            BorgRestores.Opened repository = null;
            BackupManifest manifest;
            Counted data = null;
            if (target == null) {
                // -- read where it lies: its manifest and Borg's own sizes, nothing fetched yet --------------------
                repository = openRepository(backup);
                manifest = repository.manifest();
                if (BackupManifest.PAYLOAD_BORG_GUEST.equals(manifest.payload()) && folder != null) {
                    // A guest held whole comes back whole: one folder alone is refused before the fresh backup.
                    throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_restore_machine_whole")
                        .withArg("folder", folder));
                }
            } else {
                // -- ONE judgement of staging's room, then ONE read of the whole archive, checked as it streams and
                //    pinned for the second read (pinVerified says why), before anything stops; nothing of it is
                //    unpacked or kept as a file yet --
                data = measuredData(instanceId, resolved, support, machine, volumes, List.of());
                Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
                // Its data disks' sizes are not on its row: judged once the read named them, below.
                Long knownFiles = summary.isEmpty() ? null : folder != null && machine == null ? 0L
                    : summary.get("volume_bytes") instanceof Number volumeBytes ? volumeBytes.longValue() : 0L;
                requirePinnedRoom(resolved.row(), backup, target, staging.getParent(), knownFiles, data, false);
                try {
                    pinned = pinVerified(backup, target, staging, null);
                } catch (IOException corrupt) {
                    throw this.prerequisite.apply(unreadableBackup(corrupt));
                }
                manifest = pinned.checked().manifest();
            }
            boolean export = BackupManifest.PAYLOAD_INSTANCE_EXPORT.equals(manifest.payload());
            boolean guest = BackupManifest.PAYLOAD_BORG_GUEST.equals(manifest.payload());
            if (!kind.equals(manifest.kind()) || (export || guest) != (machine != null)) {
                throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                    .withArg("payload", manifest.payload())
                    .withArg("kind", kind));
            }
            resolved.requireImage();
            lists = WriteOnceFolders.require(manifest, backup, folder);
            boolean listsOnly = folder != null && !lists.names().isEmpty();
            List<BackupManifest.HostVolumeEntry> chosen = listsOnly ? List.of() : chosenFolders(manifest, folder);
            Set<String> carried = new LinkedHashSet<>();
            Set<String> held;
            if (machine == null) {
                // One folder alone leaves the daemon's volumes as they are.
                if (folder == null) {
                    manifest.volumes().forEach(volume -> carried.add(volume.name()));
                }
                held = volumes.keySet();
            } else {
                // A machine's data disks are replaced on the disks it still attaches; one it no longer has refuses.
                manifest.disks().forEach(disk -> carried.add(disk.device()));
                held = InstanceDevices.diskSizesOf(instanceId).keySet();
            }
            if (!held.containsAll(carried)) {
                throw new DomainRefusal(HohenheimRefusalReason.BACKUP_VOLUMES_CHANGED,
                    "backup " + backupId + " carries volumes " + carried + ", instance " + instanceId
                        + " declares " + held).asFinalReport();
            }
            // A Borg archive of Docker volumes (all of them, never with one folder named): its untrusted manifest
            // must name exactly the definition's volumes, and the Docker data disk must hold each filled beside its
            // volume and each volume's proven copy, judged before the fresh backup stops anything.
            boolean dockerVolumes = BackupManifest.PAYLOAD_BORG_VOLUMES.equals(manifest.payload()) && folder == null;
            if (dockerVolumes) {
                checkRestore(() -> requireDefinitionVolumes(manifest, volumes));
                long room = Math.addExact(manifest.totalVolumeBytes(), heldVolumeBytes(resolved,
                    Objects.requireNonNull(support), volumes));
                checkRestore(() -> RestoreCapacity.require(resolved.serverId(), null, room));
            }
            // A host volume lands where its declaration still mounts it, or the restore refuses before anything stops.
            Map<String, String> declared = InstanceVolumes.declaredPaths(instanceId);
            Map<String, Long> unpacked = new LinkedHashMap<>();
            for (BackupManifest.HostVolumeEntry volume : chosen) {
                if (!volume.declaration().containerPath().equals(declared.get(volume.declaration().name()))) {
                    throw new DomainRefusal(HohenheimRefusalReason.BACKUP_VOLUMES_CHANGED,
                        "backup " + backupId + " carries host volume " + volume.declaration().name() + " at "
                            + volume.declaration().containerPath() + ", instance " + instanceId + " declares "
                            + declared).asFinalReport();
                }
                unpacked.put(volume.declaration().name(), volume.payload().size());
            }
            // Fetched beside each folder on its own area, from Borg or the pinned archive: each against its area.
            InstanceVolumes.requireRoomBeside(instanceId, serverName, unpacked,
                DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
            if (repository == null) {
                long daemonBytes = Math.addExact(manifest.totalVolumeBytes(), manifest.totalDiskBytes());
                checkRestore(() -> RestoreCapacity.require(resolved.serverId(), resolved.spec().storagePool(),
                    folder != null ? 0 : daemonBytes));
                // The files it takes whole (daemon volumes' tars, a machine's export and disks), now the read named
                // each: judged on staging beside the copy it holds, before the fresh backup stops anything.
                long files = Math.addExact(folder != null ? 0 : manifest.totalVolumeBytes(),
                    machine != null ? manifest.totalDiskBytes() : 0);
                requirePinnedRoom(resolved.row(), backup, target, staging.getParent(), files, data, true);
            }
            GuestSwap.Way swapWay = GuestSwap.Way.REFRESH;
            if (guest) {
                // Judged before the fresh backup stops anything: a restore still recorded (its stand-in noted for the
                // next start, which a new journal would forget), a virtual machine, the guest's own ID mapping, which
                // its definition put back after the swap keeps, and the room of the stand-in filled beside it.
                if (resolved.row().get(InstanceModel.RESTORE_SETTLED) != null) {
                    throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("borg_restore_guest_recorded")
                        .withArg("name", resolved.row().get(InstanceModel.NAME)));
                }
                NativeSnapshotSupport.GuestFacts facts;
                try {
                    facts = Objects.requireNonNull(machine).guestFacts(resolved.spec());
                } catch (IOException unread) {
                    throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), unread);
                }
                boolean heldMachine = BackupManifest.GuestEntry.TYPE_MACHINE.equals(Objects.requireNonNull(
                    manifest.guest(), "a guest's archive names its guest").type());
                if (facts.machine() != heldMachine) {
                    throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                        .withArg("payload", manifest.payload())
                        .withArg("kind", kind));
                }
                // A machine has no ID mapping; a system container's must be the one its archive was held under.
                Microcopy idmap = heldMachine ? null : idmapRefusal("borg_restore_idmap_in_place", resolved.row(),
                    facts.idmap(), manifest);
                if (idmap != null) {
                    throw prerequisite(idmap);
                }
                // What the guest writes once into the stand-in, and for a machine once more where the swap is a
                // refresh, which writes every image anew beside the way back's snapshot (IncusArchiveLane.replaceFrom);
                // a swap by reflink or by a container's subvolume writes nothing again (GuestSwap). Decided here,
                // before anything stops, the state files the manifest names judged by the helper as its reflink would
                // judge them. A refreshed machine's swap, and a system container's refresh (which writes only the files
                // that differ, so its figure is known only once its stand-in stands), are judged from the filled
                // stand-in before it stops (requireSwapRoom, requireRefreshRoom).
                BackupManifest.GuestEntry heldGuest = Objects.requireNonNull(manifest.guest());
                Long heldRoot = heldGuest.rootBytes();
                try {
                    swapWay = !heldMachine ? Objects.requireNonNull(machine).swapOf(resolved.spec(), 0, Map.of(),
                        List.of()) : heldRoot != null ? Objects.requireNonNull(machine).swapOf(resolved.spec(),
                        heldRoot, diskSizesOf(heldGuest), heldGuest.stateFiles()) : GuestSwap.Way.REFRESH;
                } catch (IOException unread) {
                    throw HohenheimViolations.instanceRefusal("instance_restore_failed", resolved.row(), unread);
                }
                long guestBytes = Math.multiplyExact(Objects.requireNonNull(repository).restoreBytes(),
                    1 + (heldMachine ? swapWay.copies() : 0));
                checkRestore(() -> RestoreCapacity.require(resolved.serverId(), resolved.spec().storagePool(),
                    guestBytes));
            }
            InstanceSnapshots.requirePresent(resolved.liveStatus(), resolved);
            checked.run();

            // -- the fresh backup FIRST: its capture and archive are gone before the restore stages its own --------
            int before = backupNow(instanceId, false);
            // Only added to: what the archive's folders name is there before they are put back.
            lists.putBack(instanceId);
            if (guest) {
                return replaceGuestFromRepository(Objects.requireNonNull(repository), instanceId, serverName,
                    Objects.requireNonNull(machine), manifest, unpacked.keySet(), before, backupId, swapWay);
            }
            if (repository != null) {
                return replaceFromRepository(repository, instanceId, serverName, support, volumes, unpacked.keySet(),
                    before, backupId, dockerVolumes);
            }
            BackupArchive.Pinned read = Objects.requireNonNull(pinned);
            Map<String, String> keptEntries = BackupArchive.hostVolumeEntries(manifest);
            keptEntries.keySet().retainAll(unpacked.keySet());
            // Read BEFORE resolve derives the environment (InstanceDatabaseLinks.credentialGenerations says why); the
            // backup's cold capture redeployed the workload, so it is resolved again.
            Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
            Resolved current = this.instances.resolve(instanceId);
            InstanceStatus live = current.liveStatus();
            InstanceSnapshots.requirePresent(live, current);
            Map<String, Path> tars;
            Map<String, Path> disks;
            Path machineExport;
            Map<String, String> copies = Map.of();
            // Recorded BEFORE anything is fetched, so each folder fetched beside the app's and its copy is a line of
            // its journal before it exists and a restart removes them (replaceFromRepository).
            InstanceSnapshots.beginRestore(instanceId, null, before, live.running());
            // A backup's export is read by the controller itself: no helper of this restore is ever left to end.
            InstanceSnapshots.markHelperless(instanceId);
            try (BackupArchive.Cursor cursor = read.cursor(BackupKeys.of(keyring()))) {
                // The second read goes forward as the archive holds them: the folders first, then the files; the
                // whole read judged BEFORE anything is put back, so a failure leaves the app as it was.
                copies = InstanceVolumes.unpackBeside(instanceId, serverName, read.checked().inOrder(keptEntries),
                    streamedFiller(cursor, keptEntries, null, false));
                tars = folder != null ? Map.of() : cursor.volumes(staging.resolve("volumes"));
                disks = machine != null ? cursor.disks(staging.resolve("disks")) : Map.of();
                judged(cursor);
                machineExport = machine != null ? exportOf(tars) : null;
            } catch (IOException | RuntimeException notFetched) {
                // It removed what it made; nothing of the app changed.
                InstanceVolumes.deleteSnapshots(serverName, copies.values());
                endFailedFetch(instanceId, serverName);
                throw notFetched instanceof IOException unreadable ? unreadableBackup(unreadable)
                    : (RuntimeException) notFetched;
            }
            // Read whole and judged: its copy goes before the swap stages the way back beside the files.
            read.close();
            FileTrees.deleteQuietly(pinnedCopyIn(staging));
            List<String> notRestored = new ArrayList<>();
            if (machine != null) {
                boolean container;
                try {
                    container = !machine.guestFacts(current.spec()).machine();
                } catch (IOException unread) {
                    InstanceVolumes.deleteSnapshots(serverName, copies.values());
                    endFailedFetch(instanceId, serverName);
                    throw HohenheimViolations.instanceRefusal("instance_restore_failed", current.row(), unread);
                }
                if (container) {
                    notRestored.addAll(replaceContainerFromExport(current, serverName, machine,
                        Objects.requireNonNull(machineExport), manifest.mayCarryExtraNics(),
                        manifest.totalVolumeBytes(), copies, live.running(), before));
                } else {
                    InstanceSnapshots.replaceMachine(this.instances, current, machine,
                        Objects.requireNonNull(machineExport), disks, manifest.mayCarryExtraNics(), copies,
                        live.running(), before);
                }
            } else {
                InstanceSnapshots.replaceVolumes(this.instances, current, support, volumes, tars, Map.of(), copies,
                    credentials, live.running(), before, true);
            }
            History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
                HohenheimActivityAction.RESTORED_BACKUP, Map.of(HohenheimActivityAction.BACKUP_KEY, backupId)));
            Blast.log("BACKUP: restored backup", backupId, "in place onto instance", instanceId,
                "after backup", before);
            return new InPlace(before, live.running(), null, List.of(), null, List.copyOf(notRestored), List.of(),
                List.of());
        } finally {
            if (lists != null) {
                lists.close();
            }
            if (pinned != null) {
                pinned.close();
            }
            FileTrees.deleteQuietly(staging);
        }
    }

    /**
     * Fetches the named kept folders of a Borg backup beside an app's own, and for an archive of its Docker volumes
     * fills a volume beside each of those ({@link #fillBeside}), then puts them back as a snapshot's copies are: the
     * app stopped for the swap alone, its rollback point the way back, its Docker volumes swapped by proven copies
     * (InstanceSnapshots.replaceFilledVolumes).
     *
     * AIDEV-NOTE: recorded before the first fetch (InstanceSnapshots.beginRestore), so a restart in the middle finds
     * each fetched folder and its copy, and each volume filled beside, in the restore's journal; the put back keeps
     * those lines and removes the copies before the record ends.
     *
     * @param dockerVolumes whether the archive's Docker volumes are put back with the folders
     */
    private @NonNull InPlace replaceFromRepository(BorgRestores.@NonNull Opened repository, int instanceId,
                                                   @NonNull String serverName,
                                                   @NonNull VolumeSnapshotSupport support,
                                                   @NonNull Map<String, String> volumes,
                                                   @NonNull Collection<String> folders, int before, int backupId,
                                                   boolean dockerVolumes) {
        Map<Integer, Integer> credentials = InstanceDatabaseLinks.credentialGenerations(instanceId);
        Resolved current = this.instances.resolve(instanceId);
        InstanceStatus live = current.liveStatus();
        InstanceSnapshots.requirePresent(live, current);
        InstanceSnapshots.beginRestore(instanceId, null, before, live.running());
        Map<String, String> copies = Map.of();
        Map<String, String> beside = Map.of();
        try {
            copies = InstanceVolumes.unpackBeside(instanceId, serverName, folders,
                BorgRestores.filler(repository, instanceId, serverName, null));
            if (dockerVolumes) {
                beside = fillBeside(repository, current, support, serverName, backupId);
            }
        } catch (IOException | RuntimeException notFetched) {
            // What it made goes once no helper of it is left writing; nothing of the app changed.
            if (dockerVolumes) {
                endFailedVolumeFill(current, serverName, copies);
            } else {
                endFailedFetch(instanceId, serverName);
            }
            throw notFetched instanceof RuntimeException refused ? refused
                : HohenheimViolations.instanceRefusal("instance_restore_undone", current.row(), notFetched);
        }
        List<String> kept = List.of();
        if (dockerVolumes) {
            kept = List.copyOf(InstanceSnapshots.replaceFilledVolumes(this.instances, current, support, beside,
                InstanceSnapshots.keptSuffix(backupId), copies, credentials, live.running(), before).values());
        } else {
            InstanceSnapshots.replaceVolumes(this.instances, current, support, volumes, Map.of(), Map.of(), copies,
                credentials, live.running(), before, true);
        }
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
            HohenheimActivityAction.RESTORED_BACKUP, Map.of(HohenheimActivityAction.BACKUP_KEY, backupId)));
        Blast.log("BACKUP: restored the folders", copies.keySet(), "and Docker volumes", beside.keySet(),
            "of Borg backup", backupId, "in place onto", instanceId, "after backup", before);
        // A stopped app is handed back stopped, so no start is confirmed: what it keeps is kept for its backup taken
        // before, not found complete (InstanceSnapshots.FilledVolumes.forget).
        return new InPlace(before, live.running() && kept.isEmpty(), null, List.of(), null, List.of(),
            live.running() ? kept : List.of(), live.running() ? List.of() : kept);
    }

    /**
     * Makes EMPTY beside each of a Docker app's volumes one under a name noted in the restore's journal before it is
     * made (InstanceSnapshots.notingBeside), and fills it from the backup's archive while the app runs, each counted
     * back (BorgRestores.fillVolumes).
     *
     * AIDEV-NOTE: the manifest is judged against the definition again here: the fresh backup taken since redeployed
     * the app. The bind guard admits a filler only to volumes the journal notes and whose name is one of the
     * definition's volumes' (InstanceBackups.isFillableVolumeOf).
     *
     * @return each of the app's daemon volumes to the volume filled beside it
     */
    private static @NonNull Map<String, String> fillBeside(BorgRestores.@NonNull Opened repository,
                                                           @NonNull Resolved current,
                                                           @NonNull VolumeSnapshotSupport support,
                                                           @NonNull String serverName, int backupId)
            throws IOException {
        int instanceId = current.row().get(InstanceModel.ID);
        BackupManifest manifest = repository.manifest();
        Map<String, String> logical = InstanceSnapshots.logicalVolumes(current);
        requireDefinitionVolumes(manifest, logical);
        Map<String, String> named = support.daemonVolumeNames(current.spec(), logical);
        Map<String, String> beside = new LinkedHashMap<>();
        Map<String, String> byPosition = new LinkedHashMap<>();
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            String filled = InstanceSnapshots.besideName(named.get(volume.name()), backupId);
            beside.put(named.get(volume.name()), filled);
            byPosition.put(volume.file(), filled);
        }
        support.makeEmptyVolumes(current.spec(), beside.values(), InstanceSnapshots.notingBeside(instanceId));
        BorgRestores.fillVolumes(repository, instanceId, serverName, byPosition);
        return beside;
    }

    /**
     * Ends the record of an in-place restore whose fill of Docker volumes beside the app's failed, once no helper of
     * it is left writing: the volumes it filled and what was fetched beside the folders removed. A writer that cannot
     * be ended, or a volume that cannot be removed, keeps the record, so the next start removes them by its notes; a
     * folder copy that cannot be removed outlives the record in its journal, for a person to remove.
     */
    private static void endFailedVolumeFill(@NonNull Resolved current, @NonNull String serverName,
                                            @NonNull Map<String, String> copies) {
        int instanceId = current.row().get(InstanceModel.ID);
        if (!BorgHelper.endRestores(serverName, instanceId)) {
            Blast.log("BACKUP: the restore of app", instanceId, "stays recorded: a helper of its fill may still run"
                + " on", serverName, "- the next start ends it");
            return;
        }
        List<String> left = InstanceVolumes.removeUnpackedCopies(serverName, copies);
        Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        if (row != null && !InstanceSnapshots.takeBackVolumeNotes(current, row.get(InstanceModel.RESTORE_MADE),
                false).isEmpty()) {
            Blast.log("BACKUP: the restore of app", instanceId, "stays recorded: the next start removes what it filled");
            return;
        }
        InstanceSnapshots.endRestore(instanceId, left);
    }

    /**
     * @return the bytes the app's Docker volumes hold now, as the daemon counts them
     * @throws Violations {@code restore_capacity_unknown} when the daemon cannot count one of them: unknown room is
     *                    never taken for enough
     */
    private long heldVolumeBytes(@NonNull Resolved resolved, @NonNull VolumeSnapshotSupport support,
                                 @NonNull Map<String, String> volumes) {
        String reason = "the daemon does not count what one of its Docker volumes holds";
        try {
            Long bytes = support.volumeBytes(resolved.spec(), volumes);
            if (bytes != null) {
                return bytes;
            }
        } catch (IOException unasked) {
            reason = HohenheimViolations.reasonOf(unasked);
        }
        throw this.prerequisite.apply(Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity_unknown")
            .withArg("server", HostModel.labelOf(resolved.serverId())).withArg("reason", reason)));
    }

    /**
     * @throws Violations {@code borg_restore_volumes_differ} unless the untrusted manifest's Docker volumes are exactly
     *                    the definition's logical volumes, each at the same path
     */
    private static void requireDefinitionVolumes(@NonNull BackupManifest manifest,
                                                 @NonNull Map<String, String> logical) {
        Map<String, String> held = new LinkedHashMap<>();
        manifest.volumes().forEach(volume -> held.put(volume.name(), volume.containerPath()));
        if (!held.equals(logical) || held.size() != manifest.volumes().size()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_restore_volumes_differ")
                .withArg("name", manifest.instanceName())
                .withArg("volumes", String.join(", ", held.values())));
        }
    }

    /**
     * Puts a system container or a virtual machine held whole in a Borg archive back in place (design BG8 2e): a
     * stand-in made EMPTY beside the running guest (a machine's with new data disks of the archive's sizes), noted in
     * the restore's journal before each part is asked for, filled by a helper and counted back while the guest runs
     * (a container's ID mapping compared with the archive's, a machine's root size and TPM devices); only then is the
     * guest stopped and replaced from it with its data disks (InstanceSnapshots.replaceGuest), keeping its handle,
     * definition, MAC and addresses.
     *
     * AIDEV-NOTE: anything that ends it before the swap (a helper killed or stopped, a count back unread, a guard, a
     * machine's state file not confirmed) leaves the guest as it was and running: its writer ended, the stand-in with
     * its volumes and what was fetched beside the folders removed, the record ended. A writer that cannot be ended
     * keeps the record, so the next start ends it and takes the stand-in back by its note
     * (InstanceSnapshots.endHandedBack), never by its name.
     */
    private @NonNull InPlace replaceGuestFromRepository(BorgRestores.@NonNull Opened repository, int instanceId,
                                                        @NonNull String serverName,
                                                        @NonNull NativeSnapshotSupport support,
                                                        @NonNull BackupManifest manifest,
                                                        @NonNull Collection<String> folders, int before, int backupId,
                                                        GuestSwap.@NonNull Way swapWay) {
        Resolved current = this.instances.resolve(instanceId);
        InstanceStatus live = current.liveStatus();
        InstanceSnapshots.requirePresent(live, current);
        BackupManifest.GuestEntry held = Objects.requireNonNull(manifest.guest(), "a guest's archive names its guest");
        boolean machine = BackupManifest.GuestEntry.TYPE_MACHINE.equals(held.type());
        InstanceSpec standIn = NativeSnapshotSupport.standInOf(current.spec());
        if (machine) {
            standIn = standIn.withDataDisksGb(diskSizesOf(held));
        }
        List<String> notRestored = new ArrayList<>();
        InstanceSnapshots.beginRestore(instanceId, null, before, live.running());
        Map<String, String> copies = Map.of();
        GuestSwap.Way way = swapWay;
        try {
            if (!folders.isEmpty()) {
                copies = InstanceVolumes.unpackBeside(instanceId, serverName, folders,
                    BorgRestores.filler(repository, instanceId, serverName, null));
            }
            support.createEmpty(standIn, InstanceSnapshots.notingStandIn(instanceId));
            if (machine) {
                fillMachine(repository, instanceId, current.row(), support, standIn);
                // The filled stand-in's own files (where its firmware variables link) are judged once they stand,
                // still before the machine stops: one the reflink would refuse makes the swap a refresh here.
                if (way == GuestSwap.Way.REFLINK) {
                    way = support.swapOf(current.spec(), Objects.requireNonNull(held.rootBytes()),
                        diskSizesOf(held), held.stateFiles());
                }
                if (way == GuestSwap.Way.REFRESH) {
                    requireSwapRoom(repository, current, support, standIn);
                }
            } else {
                // Both against the archive: the stand-in's, and the guest's own, whose definition the swap keeps.
                Microcopy idmap = idmapRefusal("borg_restore_idmap_in_place", current.row(),
                    support.guestFacts(standIn).idmap(), manifest);
                if (idmap == null) {
                    idmap = idmapRefusal("borg_restore_idmap_in_place", current.row(),
                        support.guestFacts(current.spec()).idmap(), manifest);
                }
                if (idmap != null) {
                    throw Violations.ofForm(idmap);
                }
                fillGuest(repository, instanceId, current.row(), support, standIn, notRestored);
                // The filled stand-in's own subvolume is judged once it stands, still before the container stops:
                // one the exchange would refuse makes the swap a refresh here, which writes what differs.
                if (way == GuestSwap.Way.SUBVOLUME) {
                    way = support.swapOf(current.spec(), 0, Map.of(), List.of());
                }
                if (way == GuestSwap.Way.REFRESH) {
                    requireRefreshRoom(repository.restoreBytes(), current, support, notRestored);
                    notRestored.add(REFRESH_UNCOMPARED);
                }
            }
        } catch (IOException | RuntimeException notFilled) {
            endFailedFill(support, standIn, instanceId, serverName, copies, notFilled);
            throw HohenheimViolations.instanceRefusal("instance_restore_undone", current.row(), notFilled);
        }
        InstanceSnapshots.replaceGuest(this.instances, current, support, standIn.handle(),
            machine ? diskSizesOf(held).keySet() : List.of(), held.stateFiles(), way, copies, live.running(),
            before);
        notRestored.add(machine ? "the machine's own snapshots were kept as they were: each holds it as it stood"
            + " before this restore, none comes from the backup; its data disks were put back with it"
            : "the guest's own snapshots were kept as they were: each holds it as it stood before this restore, none"
            + " comes from the backup");
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
            HohenheimActivityAction.RESTORED_BACKUP, Map.of(HohenheimActivityAction.BACKUP_KEY, backupId)));
        Blast.log("BACKUP: restored the guest of Borg backup", backupId, "in place onto", instanceId, "after backup",
            before);
        return new InPlace(before, live.running(), null, List.of(), null, List.copyOf(notRestored), List.of(),
            List.of());
    }

    /**
     * Puts a system container back in place from its backup's export as a Borg archive's guest comes back
     * ({@link #replaceGuestFromRepository}): the export landed as a stand-in beside the running container, noted in
     * the restore's journal, and its swap judged from it before the container stops; then replaced from it
     * (InstanceSnapshots.replaceGuest).
     *
     * AIDEV-NOTE: a subvolume swapped in keeps the owners its files were shifted to, so it is taken only where the
     * stand-in maps IDs as the container does; any other is a refresh, whose room is measured as the Borg path's.
     *
     * @param wholeBytes what the export holds, the bound a refresh that could not be measured is counted as
     * @return the run's lines
     * @throws Violations {@code instance_restore_undone} naming why, the container as it was
     */
    private @NonNull List<String> replaceContainerFromExport(@NonNull Resolved current, @NonNull String serverName,
                                                             @NonNull NativeSnapshotSupport support,
                                                             @NonNull Path export, boolean extraNics,
                                                             long wholeBytes, @NonNull Map<String, String> copies,
                                                             boolean wasRunning, int before) {
        int instanceId = current.row().get(InstanceModel.ID);
        InstanceSpec standIn = NativeSnapshotSupport.standInOf(current.spec());
        List<String> notRestored = new ArrayList<>();
        GuestSwap.Way way;
        try {
            way = support.swapOf(current.spec(), 0, Map.of(), List.of());
            support.importBackup(standIn, export, Map.of(), extraNics, InstanceSnapshots.notingStandIn(instanceId));
            if (way == GuestSwap.Way.SUBVOLUME) {
                way = Objects.equals(support.guestFacts(standIn).idmap(), support.guestFacts(current.spec()).idmap())
                    ? support.swapOf(current.spec(), 0, Map.of(), List.of()) : GuestSwap.Way.REFRESH;
            }
            if (way == GuestSwap.Way.REFRESH) {
                requireRefreshRoom(wholeBytes, current, support, notRestored);
                notRestored.add(REFRESH_UNCOMPARED);
            }
        } catch (IOException | RuntimeException notLanded) {
            endFailedFill(support, standIn, instanceId, serverName, copies, notLanded);
            throw HohenheimViolations.instanceRefusal("instance_restore_undone", current.row(), notLanded);
        }
        InstanceSnapshots.replaceGuest(this.instances, current, support, standIn.handle(), List.of(), List.of(), way,
            copies, wasRunning, before);
        return notRestored;
    }
    /**
     * Judges, once a machine's stand-in is filled and before the machine stops, that each pool the swap writes into
     * has room for it: every {@link NativeSnapshotSupport#SWAP_BLOCK} of the stand-in's images that holds data,
     * measured by a helper reading their extents (bound as its fill bound them, under the same permit), its root
     * image on the machine's root pool, each data disk's on the pool of the machine's own disk it is copied onto.
     *
     * @throws IOException when an image could not be measured or a data disk's pool is not known: an unknown room is
     *                     not judged as room
     * @throws Violations {@code restore_capacity} naming the pool's shortfall
     */
    private static void requireSwapRoom(BorgRestores.@NonNull Opened opened, @NonNull Resolved current,
                                        @NonNull NativeSnapshotSupport support, @NonNull InstanceSpec standIn)
            throws IOException {
        int instanceId = current.row().get(InstanceModel.ID);
        NativeSnapshotSupport.GuestFolder filled = support.guestFolder(standIn);
        NativeSnapshotSupport.GuestFolder target = support.guestFolder(current.spec());
        String rootPool = support.guestFacts(current.spec()).pool();
        BackupManifest.GuestEntry held = Objects.requireNonNull(opened.manifest().guest(), "a machine's archive");
        List<BorgBackups.HeldImage> images = new ArrayList<>();
        images.add(new BorgBackups.HeldImage(ROOT_IMAGE, GUEST_BOUND + "/" + NativeSnapshotSupport.MACHINE_IMAGE));
        Map<String, String> poolOf = new LinkedHashMap<>();
        poolOf.put(ROOT_IMAGE, rootPool);
        List<String> diskFolders = new ArrayList<>();
        for (BackupManifest.GuestDisk disk : held.disks()) {
            String folder = filled.disks().get(disk.device());
            String pool = target.diskPools().get(disk.device());
            if (folder == null || pool == null) {
                throw new IOException("data disk '" + disk.device() + "' of '" + current.spec().handle() + "' or of"
                    + " its stand-in is not known, so the room its swap writes is not judged");
            }
            diskFolders.add(folder);
            images.add(new BorgBackups.HeldImage(disk.device(), "/disks/" + diskFolders.size() + "/root.img"));
            poolOf.put(disk.device(), pool);
        }
        BorgBackups.HeldBytes measured = BorgBackups.writtenBytes(BorgBackups.repositoryOf(opened.storage(),
                BorgBackups.serverOf(current.row())), instanceId,
            BorgHelper.Launch.fillingMachine(instanceId, standIn.handle(), filled.folder(), diskFolders), images,
            NativeSnapshotSupport.SWAP_BLOCK);
        if (measured == null) {
            throw new IOException("the images of the filled stand-in " + standIn.handle() + " could not be measured,"
                + " so the room its swap writes is not judged");
        }
        Map<String, Long> perPool = new LinkedHashMap<>();
        measured.written().forEach((device, bytes) -> perPool.merge(poolOf.get(device), bytes, Math::addExact));
        Blast.log("BACKUP: the swap of guest", instanceId, "writes", perPool, "(bytes per pool)");
        perPool.forEach((pool, bytes) -> RestoreCapacity.require(current.serverId(), pool, bytes));
    }

    /**
     * The line of a run whose system container was swapped by Incus's refresh, which skips a file whose size and
     * modification time match (GuestSwap.Way#REFRESH): what it did not establish.
     */
    public static final String REFRESH_UNCOMPARED = "files whose size and modification time matched the backup's were"
        + " not compared, so such a file may still hold the guest's own content instead of the backup's";

    /**
     * Judges, once a system container's stand-in is filled and before the container stops, that its root pool has
     * room for what the refresh writes: the files of the stand-in that differ from the container's own, measured by
     * its server's helper (GuestSwap#refreshBytes). Where that could not be measured the refresh is counted as the
     * whole restore written once more, the bound it never exceeds, and the run says so; on a btrfs pool such a refresh
     * is refused instead where Incus declares the container a root size, its limit not judged (GuestSwap#measured).
     *
     * @param wholeBytes  what the whole restore writes: a Borg archive's guest, or a backup's export
     * @param notRestored the run's lines, given the one that says the refresh was counted whole
     * @throws Violations {@code restore_capacity} naming the pool's shortfall
     */
    private static void requireRefreshRoom(long wholeBytes, @NonNull Resolved current,
                                           @NonNull NativeSnapshotSupport support, @NonNull List<String> notRestored)
            throws IOException {
        int instanceId = current.row().get(InstanceModel.ID);
        String pool = support.guestFacts(current.spec()).pool();
        Long measured = support.refreshBytes(current.spec());
        long writes = measured != null ? measured : wholeBytes;
        if (measured == null) {
            notRestored.add("the room its swap writes could not be measured, so it was counted as the whole restore"
                + " written once more");
        }
        long free = RestoreCapacity.availableBytesOn(current.serverId(), pool);
        Blast.log("BACKUP: the refresh of guest", instanceId, "writes", writes, "bytes", measured != null ? "(measured)"
            : "(not measured: the whole restore)", "on pool", pool, "with", free, "bytes free");
        RestoreCapacity.judge(current.serverId(), free, writes);
    }

    /** The device a machine's root image is measured under ({@link #requireSwapRoom}). */
    private static final String ROOT_IMAGE = "root";

    /**
     * Ends the record of an in-place restore of a guest cut off before its swap, once no helper is left writing into
     * its stand-in (none for a restore of an export, InstanceSnapshots.endHelpers): the stand-in taken back by its note
     * and what was fetched beside the folders removed. A writer that cannot be ended, or a stand-in that cannot be
     * taken back, keeps the record for the next start.
     */
    private static void endFailedFill(@NonNull NativeSnapshotSupport support, @NonNull InstanceSpec standIn,
                                      int instanceId, @NonNull String serverName,
                                      @NonNull Map<String, String> copies, @NonNull Throwable failure) {
        if (!InstanceSnapshots.endHelpers(instanceId, serverName)) {
            Blast.log("BACKUP: the restore of guest", instanceId, "stays recorded: a Borg helper of its fill may still"
                + " run for", serverName, "- the next start ends it once that server's Docker answers, and takes back",
                standIn.handle());
            return;
        }
        try {
            Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
            if (row != null) {
                InstanceSnapshots.takeBackStandIn(support, row);
            }
            InstanceVolumes.deleteSnapshots(serverName, copies.values());
        } catch (IOException | RuntimeException stuck) {
            failure.addSuppressed(stuck);
            Blast.log("BACKUP: the stand-in", standIn.handle(), "of guest", instanceId, "stays recorded, the next start"
                + " takes it back -", stuck.getMessage());
            return;
        }
        InstanceSnapshots.endRestore(instanceId);
    }

    /**
     * Ends the record of an in-place restore whose fetch failed, once no helper of it is left writing.
     *
     * AIDEV-NOTE: a fetch a stopping Hohenheim interrupts cannot end its helper (every call of the interrupted thread
     * is refused), and the helper goes on writing; the record is what makes the next start end it and remove what it
     * wrote (InstanceSnapshots' settle, InstanceVolumes.removeUnpacked), so it stays until no helper is left (found
     * on Daystrom 2026-12-17: the record ended, the helper ran on, nothing ever ended it).
     */
    private static void endFailedFetch(int instanceId, @NonNull String serverName) {
        if (InstanceSnapshots.endHelpers(instanceId, serverName)) {
            InstanceSnapshots.endRestore(instanceId);
        } else {
            Blast.log("BACKUP: the restore of app", instanceId, "stays recorded: a helper of its fetch may still run"
                + " on", serverName, "- the next start ends it");
        }
    }

    /**
     * @return the kept folders a restore in place puts back: every one the backup carries, or the one named
     * @throws RuntimeException {@code backup_restore_folder_unknown}, as a prerequisite, for a name it carries none of
     */
    private @NonNull List<BackupManifest.HostVolumeEntry> chosenFolders(@NonNull BackupManifest manifest,
                                                                         @Nullable String folder) {
        if (folder == null) {
            return manifest.hostVolumes();
        }
        List<String> names = new ArrayList<>();
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            if (volume.declaration().name().equals(folder)) {
                return List.of(volume);
            }
            names.add(volume.declaration().name());
        }
        throw prerequisite(HohenheimMicrocopy.VIOLATIONS.of("backup_restore_folder_unknown")
            .withArg("folder", folder).withArg("folders", ApplicationFolderRestore.listOrNone(names)));
    }

    /**
     * Puts an application's folders back as its backup holds them: its kept folders (a backup of this build carries
     * them as host volumes) and the folders it owns; its release, settings, databases and computers stay as they are.
     * Retrieved once into an encrypted copy and checked as it arrives (pinVerified), every folder judged doable and
     * the room for each unpack judged on its area; then a fresh backup of the app, each folder unpacked beside it from
     * a second read of the copy and that read judged whole BEFORE the app stops; then the
     * kept folders put back as a whole (ApplicationFolderRestore.putBack: stopped, a rollback snapshot as the way
     * back, put back, started again) and the owned ones after them (SandboxFolders.restore).
     *
     * AIDEV-NOTE: an older backup carried the kept folders through the daemon, rooted at each folder's own name
     * (manifest volumes): only a restore into a new app lays those, so in place it puts back the owned folders alone,
     * and one carrying none is refused.
     *
     * @throws DomainRefusal BACKUP_RESTORE_IN_PLACE_UNSUPPORTED for a backup that carries none of these
     */
    private @NonNull InPlace restoreFoldersInPlace(@NonNull Row backup, @NonNull Row app,
                                                   @Nullable StorageAdapter target, @Nullable String folder,
                                                   @NonNull Runnable checked) {
        int backupId = backup.get(InstanceBackupModel.ID);
        int instanceId = app.get(InstanceModel.ID);
        String kind = app.get(InstanceModel.KIND);
        if (InstanceBackupModel.foldersOf(backup).isEmpty() && InstanceBackupModel.hostVolumesOf(backup).isEmpty()
                && InstanceBackupModel.writeOnceOf(backup).isEmpty()) {
            throw unsupportedInPlace(backupId, "its instance is a " + kind + " and it carries none of its folders as"
                + " a restore in place lays them");
        }
        String serverName = HostModel.nameOf(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        Path staging = restoreStaging(backup, target, RESTORE_IN_PLACE_STAGING_PREFIX, UtcStamp.now());
        BackupArchive.Pinned pinned = null;
        WriteOnceFolders.Held lists = null;
        try {
            BorgRestores.Opened repository = null;
            BackupManifest manifest;
            List<Row> ownedRows = Models.get(SharedFolderModel.class).findOwnedBy(List.of(instanceId));
            Row serving = ApplicationReleases.ownedServing(instanceId);
            if (serving == null) {
                throw HohenheimViolations.instanceRefusal("instance_backup_failed", app,
                    new IOException("Application has no serving release to capture"));
            }
            if (target == null) {
                repository = openRepository(backup);
                manifest = repository.manifest();
            } else {
                // -- ONE judgement of staging's room, then ONE read of the whole archive into an encrypted copy,
                //    checked as it arrives, before anything stops (pinVerified says why a copy); Borg stages nothing --
                Counted[] measured = new Counted[1];
                ApplicationReleases.inScopeUnchecked(instanceId, () -> {
                    Resolved resolved = this.instances.resolve(serving.get(InstanceModel.ID));
                    measured[0] = measuredData(instanceId, resolved, InstanceSnapshots.requireSupport(resolved),
                        null, Map.of(), ownedRows);
                });
                requirePinnedRoom(app, backup, target, staging.getParent(), 0L, measured[0], false);
                try {
                    pinned = pinVerified(backup, target, staging, null);
                } catch (IOException corrupt) {
                    throw this.prerequisite.apply(unreadableBackup(corrupt));
                }
                manifest = pinned.checked().manifest();
            }
            if (!kind.equals(manifest.kind()) || (manifest.folders().isEmpty() && manifest.hostVolumes().isEmpty()
                    && manifest.writeOnce().isEmpty())) {
                throw unsupportedInPlace(backupId, "its archive carries no folder of the " + kind);
            }
            lists = WriteOnceFolders.require(manifest, backup, folder);
            boolean listsOnly = folder != null && !lists.names().isEmpty();
            List<BackupManifest.HostVolumeEntry> chosen = listsOnly ? List.of() : chosenFolders(manifest, folder);
            // The folders the app owns go back with a whole restore, each fetched beside it first; one folder alone
            // leaves them standing.
            List<BackupManifest.FolderEntry> owned = new ArrayList<>(folder != null ? List.of() : manifest.folders());
            if (pinned != null) {
                // Fetched in the order the archive holds them: its second read goes forward.
                List<String> inArchive = pinned.checked().inOrder(BackupArchive.folderEntries(manifest));
                owned.sort(Comparator.comparingInt(entry -> inArchive.indexOf(entry.name())));
            }
            // Each kept folder lands where its declaration still mounts it, or the restore refuses before anything.
            Map<String, String> declared = InstanceVolumes.declaredPaths(instanceId);
            Map<String, Long> unpacked = new LinkedHashMap<>();
            for (BackupManifest.HostVolumeEntry volume : chosen) {
                if (!volume.declaration().containerPath().equals(declared.get(volume.declaration().name()))) {
                    throw new DomainRefusal(HohenheimRefusalReason.BACKUP_VOLUMES_CHANGED,
                        "backup " + backupId + " carries folder " + volume.declaration().name() + " at "
                            + volume.declaration().containerPath() + ", app " + instanceId + " declares "
                            + declared).asFinalReport();
                }
                unpacked.put(volume.declaration().name(), volume.payload().size());
            }
            if (unpacked.isEmpty() && owned.isEmpty() && lists.names().isEmpty()) {
                throw unsupportedInPlace(backupId, "it puts back no folder of the " + kind + " from this archive");
            }
            if (!unpacked.isEmpty()) {
                // ZFS refused by name before anything stops (its revert destroys the later snapshots).
                InstanceVolumes.requireRestorableInPlace(app, serverName);
            }
            if (!owned.isEmpty()) {
                SandboxFolders.requireRestorable(app, owned);
            }
            InstanceVolumes.requireRoomBeside(instanceId, serverName, unpacked,
                DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
            checked.run();

            int before = backupNow(instanceId, false);
            // Only added to: what the archive's folders name is there before they are put back.
            lists.putBack(instanceId);
            // The second read of the pinned copy, opened at its first fill; a Borg backup's folders come from Borg.
            BackupArchive.Cursor cursor = pinned == null ? null : pinned.cursor(BackupKeys.of(keyring()));
            Map<String, String> keptEntries = BackupArchive.hostVolumeEntries(manifest);
            keptEntries.keySet().retainAll(unpacked.keySet());
            Row beforeRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(before),
                "the backup taken just before");
            Row incus = owned.isEmpty() ? null : Computers.incusOf(app);
            InstanceVolumes.Filler ownedFiller = cursor != null
                ? streamedFiller(cursor, BackupArchive.folderEntries(manifest), null, true)
                : incus != null ? BorgRestores.ownedFiller(repository, instanceId, HostModel.nameOf(incus.get(
                    HostModel.ID))) : null;
            ApplicationFolderRestore.PutBack kept = null;
            List<SandboxFolders.PutBackFolders> put = new ArrayList<>(1);
            List<SandboxFolders.Swapped> swapped = new ArrayList<>();
            Map<String, String> ownedCopies = new LinkedHashMap<>();
            String stamp = UtcStamp.now();
            Runnable ownedBack = owned.isEmpty() ? null : () -> put.add(SandboxFolders.restore(instanceId, owned,
                ownedFiller, ownedCopies, stamp, swapped));
            Map<String, String> copies = Map.of();
            // Recorded BEFORE anything is fetched, so each fetched folder and its copy is a line of its journal before
            // it exists and a restart removes them (ApplicationFolderRestore.settleInterrupted). Fetched beside the
            // folders while the app still runs: the app stops for the swap alone.
            InstanceSnapshots.beginRestore(instanceId, null, before,
                this.instances.liveStatus(serving.get(InstanceModel.ID)).running());
            try {
                try {
                    copies = repository != null ? InstanceVolumes.unpackBeside(instanceId, serverName,
                        unpacked.keySet(), BorgRestores.filler(repository, instanceId, serverName, null))
                        : InstanceVolumes.unpackBeside(instanceId, serverName,
                        Objects.requireNonNull(pinned).checked().inOrder(keptEntries),
                        streamedFiller(Objects.requireNonNull(cursor), keptEntries, null, false));
                    if (!owned.isEmpty()) {
                        ownedCopies.putAll(SandboxFolders.fetch(instanceId, owned, ownedFiller, stamp));
                    }
                    if (cursor != null) {
                        // The whole second read judged BEFORE anything is put back: a failure removes every copy
                        // fetched and leaves the app as it was.
                        judged(cursor);
                    }
                } catch (RuntimeException notFetched) {
                    // It removed what it made; nothing of the app changed.
                    InstanceVolumes.deleteSnapshots(serverName, copies.values());
                    endFailedFetch(instanceId, serverName);
                    throw notFetched;
                }
                if (!copies.isEmpty()) {
                    // The folders it owns go back in the same stop, after its kept ones: one step, or none at all
                    // (putBack removes the kept copies before the restore's record ends, on every way out).
                    try {
                        kept = ApplicationFolderRestore.putBack(this.instances, new InstanceSnapshots(this.instances),
                            app, copies, true, ownedBack);
                    } catch (RuntimeException undone) {
                        // A start that failed on both: the owned folders go back as they were too.
                        List<String> notBack = SandboxFolders.swapBack(swapped, undone);
                        if (!notBack.isEmpty()) {
                            // Never "undone" while one of them is not: each named, its way back kept on its server.
                            Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS
                                .of("backup_folder_not_put_back").withArg("name", notBack.getFirst())
                                .withArg("reason", HohenheimViolations.reasonOf(undone)).withArg("left", "")
                                .withArg("stuck", HohenheimMicrocopy.VIOLATIONS.of("backup_folders_not_back")
                                    .withArg("names", String.join(", ", notBack))));
                            refused.initCause(undone);
                            throw refused;
                        }
                        throw undone;
                    }
                    ApplicationFolderRestore.tellRestored(app, backup.get(InstanceBackupModel.STARTED_AT),
                        copies.keySet(), kept);
                } else if (ownedBack != null) {
                    // Owned folders alone: none of their computers runs, the app goes on running.
                    InstanceSnapshots.markPutBack(instanceId, true);
                    try {
                        ownedBack.run();
                        InstanceSnapshots.markPutBack(instanceId, false);
                    } finally {
                        InstanceSnapshots.endRestore(instanceId);
                    }
                } else {
                    InstanceSnapshots.endRestore(instanceId);
                }
                // The restore stands: what the owned folders held goes; the backup taken first holds it.
                for (SandboxFolders.Swapped each : swapped) {
                    try {
                        SharedFolders.dropWayBack(each.folder(), each.back());
                    } catch (RuntimeException left) {
                        Blast.log("BACKUP: could not remove the way back", each.back(), "of an owned folder -",
                            left.getMessage());
                    }
                }
            } finally {
                SandboxFolders.dropCopies(instanceId, ownedCopies);
                if (cursor != null) {
                    cursor.close();
                }
            }
            SandboxFolders.PutBackFolders folders = put.isEmpty() ? null : put.getFirst();
            History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
                HohenheimActivityAction.RESTORED_BACKUP, Map.of(HohenheimActivityAction.BACKUP_KEY, backupId)));
            Blast.log("BACKUP: restored the folders", copies.keySet(), folders == null ? List.of() : folders.folders(),
                "of backup", backupId, "onto app", instanceId, "after backup", before, "- the way back is backup",
                InstanceBackupModel.title(beforeRow));
            // Proven only where a start ran on the kept folders put back; owned folders alone prove nothing more.
            boolean proven = kept == null || kept.started() != null && kept.started().running();
            return new InPlace(before, proven, folders, List.copyOf(copies.keySet()),
                kept == null ? null : kept.wayBack(), List.of(), List.of(), List.of());
        } catch (IOException unreadable) {
            throw unreadableBackup(unreadable);
        } finally {
            if (lists != null) {
                lists.close();
            }
            if (pinned != null) {
                pinned.close();
            }
            FileTrees.deleteQuietly(staging);
        }
    }

    /**
     * What an in-place restore answers.
     *
     * @param before  the id of the backup taken just before the restore
     * @param proven  whether the app ran and its start proved the restored data; a stopped app is handed back stopped
     * @param folders what a restore of an application's owned folders put back, null for every other in-place restore
     * @param kept    the kept folders of an application put back, none for every other in-place restore
     * @param wayBack the snapshot holding what those kept folders held until then, null when none was put back
     * @param notRestored what the restore did not put back, as English operator diagnostics (Restored.notRestored's
     *                    rule); none for every restore but a guest's
     * @param unconfirmed the proven copies of the app's Docker volumes kept because whether it runs on the restored
     *                    ones could not be established; none for every other outcome and restore
     * @param unbacked    the proven copies of a stopped app's Docker volumes kept because the backup taken before
     *                    could not be confirmed complete; none for every other outcome and restore
     */
    public record InPlace(int before, boolean proven, SandboxFolders.@Nullable PutBackFolders folders,
                          @NonNull List<String> kept, @Nullable Integer wayBack, @NonNull List<String> notRestored,
                          @NonNull List<String> unconfirmed, @NonNull List<String> unbacked) {
    }

    private static @NonNull DomainRefusal unsupportedInPlace(int backupId, @NonNull String why) {
        return new DomainRefusal(HohenheimRefusalReason.BACKUP_RESTORE_IN_PLACE_UNSUPPORTED,
            "backup " + backupId + " cannot be restored in place: " + why).asFinalReport();
    }

    /** @return the whole-machine export an instance_export archive carries */
    private static @NonNull Path exportOf(@NonNull Map<String, Path> tars) throws IOException {
        Path export = tars.get("instance");
        if (export == null) {
            throw new IOException("Backup archive carries no 'instance'"
                + " payload entry for its instance_export manifest");
        }
        return export;
    }

    /**
     * Land a verified archive's payload in a freshly created record: count what the
     * database re-materialized, then rebuild the workload from the export (native lane)
     * or create it and restore its volume tars.
     *
     * @param credentials the attachments' credential generations, read before {@code resolved} derived its
     *                    environment: what the volume lane's create records, as a deploy does
     */
    private static void restorePayload(@Nullable InstanceProfile profile, int newId,
                                       @NonNull BackupManifest manifest,
                                       @NonNull Resolved resolved,
                                       @NonNull Map<Integer, Integer> credentials,
                                       @NonNull Payload payload,
                                       @NonNull Path staging,
                                       @NonNull List<String> notRestored) throws IOException {
        // Count what the DATABASE now holds, before a single byte of payload moves: a
        // re-materialization that wrote less than the manifest declares must stop the
        // restore, never deploy a workload whose config files or variables silently did
        // not come back.
        requireRematerialized(profile, newId);
        // Host volumes land on the host's volume storage BEFORE the workload: an import validates its directory
        // devices against the paths, and a created container binds them.
        String serverName = HostModel.nameOf(resolved.serverId());
        payload.landFolders(newId, serverName, resolved.handler().volumeOwnerUid(newId, serverName),
            staging.resolve("host-volumes"));
        if (BackupManifest.PAYLOAD_INSTANCE_EXPORT.equals(manifest.payload())) {
            // Native lane: the daemon rebuilds the whole instance from its own export;
            // the deploy after the window CONVERGES onto it (the incus driver never
            // replaces an owned instance from its image).
            if (!(resolved.runtime() instanceof NativeSnapshotSupport nativeSupport)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                    .withArg("payload", manifest.payload())
                    .withArg("kind", manifest.kind()));
            }
            Map<String, Path> tars = payload.volumes(staging.resolve("volumes"));
            Path export = exportOf(tars);
            // The export keeps a machine's ISO drives, extra NICs and data disks (an import onto a host holding the
            // ISO lands them), so the new record gets the rows for what the daemon now holds, under the names it
            // holds them. The disks the backup carries get theirs FIRST: their quota is judged before anything lands.
            Map<String, Integer> diskSizes = new LinkedHashMap<>();
            manifest.disks().forEach(disk -> diskSizes.put(disk.device(), disk.sizeGb()));
            InstanceDevices.recordRestoredDisks(newId, diskSizes);
            Map<String, Path> disks = payload.disks(staging.resolve("disks"));
            // The ports are claimed on this host before the workload lands, so its proxies forward the numbers the
            // record now holds; the deploy that starts it reuses these claims.
            InstanceSpec spec = resolved.spec().withDataDisksGb(diskSizes).withPreallocatedPorts(
                PortPublications.reserve(newId, resolved.serverId(), resolved.spec().publications()));
            InstanceDevices.recordImportedDevices(newId,
                nativeSupport.importBackup(spec, export, disks, manifest.mayCarryExtraNics(),
                    LandingJournal.noting(resolved.row())));
        } else if (BackupManifest.PAYLOAD_BORG_GUEST.equals(manifest.payload())) {
            landGuest(newId, manifest, resolved, payload, notRestored);
        } else {
            VolumeSnapshotSupport support = InstanceSnapshots.requireSupport(resolved);
            // Read once its image is here and its workload made (below): the volumes the image keeps are among them.
            // Its host ports claimed as a deploy claims them: the container it lands in publishes what it declares,
            // and the deploy that starts it reuses these claims.
            InstanceSpec spec = PortPublications.ensureClaimed(resolved, newId);
            // What it is made from is made present here first, as its deploy would make it (a runtime image this host
            // never built is built, an image pulled), so the create never fetches what no registry holds.
            Integer runtimeImageId = resolved.row().get(InstanceModel.RUNTIME_IMAGE_ID);
            HostPreparation missing = resolved.handler().missingImageOn(serverName, resolved.settings(),
                runtimeImageId == null ? null : Models.get(RuntimeImageModel.class).findById(runtimeImageId));
            if (missing != null) {
                missing.make();
            }
            // An archive of the app's Docker volumes: each volume made EMPTY and filled before the create first
            // mounts it, so the daemon never lays the image's files into it.
            Set<String> landed = BackupManifest.PAYLOAD_BORG_VOLUMES.equals(manifest.payload())
                ? landDockerVolumes(newId, manifest, resolved, support, spec, payload, serverName) : Set.of();
            if (LandingJournal.journaled(resolved.row())) {
                // A landing of its own creates only under names nothing holds, noting what it makes.
                if (!(resolved.runtime() instanceof LandingCreateSupport landing)) {
                    throw new IOException("The server of app " + newId + " no longer lands a new workload it can"
                        + " take back");
                }
                landing.createLanding(spec, LandingJournal.noting(resolved.row()), landed);
            } else {
                resolved.runtime().create(spec);
            }
            InstanceDatabaseLinks.stampDeployed(credentials);
            Map<String, String> volumes = InstanceSnapshots.daemonRestoreTargets(resolved);
            Map<String, Path> tars = payload.volumes(staging.resolve("volumes"));
            support.restoreVolumes(spec, volumes, tars);
        }
    }

    /**
     * Makes a new app's Docker volumes EMPTY and fills them from its Borg archive of them before its workload is
     * created (BorgRestores.fillVolumes), each by its daemon name recomputed from the NEW app's definition.
     *
     * AIDEV-NOTE: the manifest is untrusted: its volumes must be exactly the definition's, each logical name at the
     * same path, or the restore is refused before any volume is made. A volume the image declares is the kept volume
     * of its path (DockerInstanceRuntime.keptImageVolumes), which the create mounts by that name, so it mounts the
     * filled one; the daemon copies the image's files only into an empty one.
     *
     * @return the volumes made, by their daemon names, noted in the landing's journal before each was made
     */
    private static @NonNull Set<String> landDockerVolumes(int newId, @NonNull BackupManifest manifest,
                                                          @NonNull Resolved resolved,
                                                          @NonNull VolumeSnapshotSupport support,
                                                          @NonNull InstanceSpec spec, @NonNull Payload payload,
                                                          @NonNull String serverName) throws IOException {
        if (!(payload instanceof RepositoryPayload repository) || !LandingJournal.journaled(resolved.row())
                || !(resolved.runtime() instanceof LandingCreateSupport landing)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                .withArg("payload", manifest.payload())
                .withArg("kind", manifest.kind()));
        }
        Map<String, String> logical = InstanceSnapshots.logicalVolumes(resolved);
        requireDefinitionVolumes(manifest, logical);
        Map<String, String> named = support.daemonVolumeNames(spec, logical);
        Map<String, String> byPosition = new LinkedHashMap<>();
        manifest.volumes().forEach(volume -> byPosition.put(volume.file(), named.get(volume.name())));
        Set<String> landed = landing.landVolumes(spec, LandingJournal.noting(resolved.row()));
        if (!landed.containsAll(byPosition.values())) {
            throw new IOException("The volumes made for app " + newId + " " + landed + " are not those its definition"
                + " names " + byPosition.values() + ", so none is filled");
        }
        BorgRestores.fillVolumes(repository.opened(), newId, serverName, byPosition);
        return landed;
    }

    /**
     * Lands a system container or a virtual machine held whole in a Borg archive as the new record's guest: made
     * EMPTY under its own handle (a machine with new data disks of the archive's sizes, recorded first), never
     * started, then filled by a helper and counted back; the deploy after the window converges onto it and starts it,
     * as after an import.
     *
     * AIDEV-NOTE: a container's ID mapping other than the one it was held under would shift every owner on disk a
     * second time at its first start, so it is refused before anything is written into it; a machine has none (its
     * files' owners are Incus's, given at its start: measured on Daystrom 2026-12-19). Each device node a container's
     * archive holds is said in {@code notRestored}: no helper makes one, and a guest's {@code /dev} is made at its
     * start.
     */
    private static void landGuest(int newId, @NonNull BackupManifest manifest, @NonNull Resolved resolved,
                                  @NonNull Payload payload, @NonNull List<String> notRestored) throws IOException {
        if (!(resolved.runtime() instanceof NativeSnapshotSupport nativeSupport)
                || !(payload instanceof RepositoryPayload repository) || manifest.guest() == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                .withArg("payload", manifest.payload())
                .withArg("kind", manifest.kind()));
        }
        boolean machine = BackupManifest.GuestEntry.TYPE_MACHINE.equals(manifest.guest().type());
        // Its host ports claimed before it lands, as an import's: the proxies of its create forward the record's.
        InstanceSpec spec = resolved.spec().withPreallocatedPorts(
            PortPublications.reserve(newId, resolved.serverId(), resolved.spec().publications()));
        if (machine) {
            Map<String, Integer> diskSizes = diskSizesOf(manifest.guest());
            InstanceDevices.recordRestoredDisks(newId, diskSizes);
            spec = spec.withDataDisksGb(diskSizes);
        }
        nativeSupport.createEmpty(spec, LandingJournal.noting(resolved.row()));
        NativeSnapshotSupport.GuestFacts facts = nativeSupport.guestFacts(spec);
        if (facts.machine() != machine) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_payload_mismatch")
                .withArg("payload", manifest.payload())
                .withArg("kind", manifest.kind()));
        }
        if (machine) {
            fillMachine(repository.opened(), newId, resolved.row(), nativeSupport, spec);
            return;
        }
        Microcopy idmap = idmapRefusal("borg_restore_idmap", resolved.row(), facts.idmap(), manifest);
        if (idmap != null) {
            throw Violations.ofForm(idmap);
        }
        fillGuest(repository.opened(), newId, resolved.row(), nativeSupport, spec, notRestored);
    }

    /** @return a machine's data disks as its archive names them, by device in archive order, each in GiB */
    private static @NonNull Map<String, Integer> diskSizesOf(BackupManifest.@NonNull GuestEntry held) {
        Map<String, Integer> sizes = new LinkedHashMap<>();
        held.disks().forEach(disk -> sizes.put(disk.device(), disk.sizeGb()));
        return sizes;
    }

    /**
     * Fills the never started machine {@code spec} of the record {@code instanceId} from its archive by a helper
     * (BorgRestores.fillMachine), once its root disk holds the archive's size and it has every TPM device whose state
     * the archive holds; its folder, data disks and TPM devices recomputed from its daemon.
     *
     * @throws Violations naming the size or TPM device that differs, or the state file not confirmed: never started
     */
    private static void fillMachine(BorgRestores.@NonNull Opened opened, int instanceId, @NonNull Row record,
                                    @NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec)
            throws IOException {
        BackupManifest.GuestEntry held = Objects.requireNonNull(opened.manifest().guest(), "a machine's archive");
        NativeSnapshotSupport.GuestFolder folder = support.guestFolder(spec);
        if (!folder.stopped()) {
            throw new IOException("The machine '" + spec.handle() + "' is not stopped, so nothing is written into it");
        }
        // Incus neither resizes nor refuses an image of another size (measured on Daystrom 2026-12-19): equal or not
        // filled. An unknown size is not equal.
        List<NativeSnapshotSupport.SizedDisk> disks = support.guestFacts(spec).disks();
        Long now = disks.isEmpty() ? null : disks.getFirst().bytes();
        if (now == null || !now.equals(held.rootBytes())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_restore_machine_root")
                .withArg("name", record.get(InstanceModel.NAME))
                .withArg("now", now == null ? "-" : String.valueOf(now))
                .withArg("then", String.valueOf(held.rootBytes())));
        }
        for (String file : held.stateFiles()) {
            int slash = file.indexOf('/');
            if (file.startsWith("tpm.") && slash > 4 && !folder.tpms().contains(file.substring(4, slash))) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_restore_machine_tpm")
                    .withArg("name", record.get(InstanceModel.NAME))
                    .withArg("device", file.substring(4, slash)));
            }
        }
        BorgRestores.fillMachine(opened, instanceId, BorgBackups.serverOf(record), spec.handle(), folder,
            String.valueOf((Object) record.get(InstanceModel.NAME)));
    }

    /**
     * @param key the words of the refusal, naming {@code name}, {@code now} and {@code then}
     * @return the refusal of a guest that would start under another ID mapping than its archive was held under, null
     *         when they are the same
     */
    private static @Nullable Microcopy idmapRefusal(@NonNull String key, @NonNull Row record, @Nullable String now,
                                                    @NonNull BackupManifest manifest) {
        String held = Objects.requireNonNull(manifest.guest(), "a guest's archive names its guest").idmap();
        return Objects.equals(now, held) ? null : HohenheimMicrocopy.VIOLATIONS.of(key)
            .withArg("name", record.get(InstanceModel.NAME))
            .withArg("now", Objects.requireNonNullElse(now, "-"))
            .withArg("then", Objects.requireNonNullElse(held, "-"));
    }

    /**
     * Fills the stopped guest {@code spec} of the record {@code instanceId} from its archive by a helper
     * (BorgRestores.fillGuest), its folder recomputed from its daemon; each device node the archive holds is said in
     * {@code notRestored}: no helper makes one, and a guest's {@code /dev} is made at its start.
     */
    private static void fillGuest(BorgRestores.@NonNull Opened opened, int instanceId, @NonNull Row record,
                                  @NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec,
                                  @NonNull List<String> notRestored) throws IOException {
        NativeSnapshotSupport.GuestFolder folder = support.guestFolder(spec);
        if (!folder.stopped()) {
            throw new IOException("The guest '" + spec.handle() + "' is not stopped, so nothing is written into it");
        }
        for (String path : BorgRestores.fillGuest(opened, instanceId, BorgBackups.serverOf(record), spec.handle(),
                folder.folder())) {
            notRestored.add("the device node " + path + " was not put back: no helper makes one, and a guest's /dev"
                + " is made at its start");
        }
    }

    /**
     * Remove a backup's artifact from its target and delete the row.
     *
     * AIDEV-NOTE: a backup outlives its instance; once the instance's id is cleared no grant can name it, so the
     * operator alone governs the row (the admin entry's survivingArchive parent offers it there).
     */
    public void delete(int backupId) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        if (backup == null) {
            return;
        }
        Integer instanceId = backup.get(InstanceBackupModel.INSTANCE_ID);
        if (instanceId == null) {
            HohenheimAccess.requireOperatorOperation();
        } else {
            HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.BACKUPS);
        }
        Integer storageId = backup.get(InstanceBackupModel.TARGET_ID);
        Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
        if (BorgBackups.isBorg(storage)) {
            BorgBackups.delete(backup, Objects.requireNonNull(storage));
            // Its read list goes with it (ruling B3); a backup reconcile finds gone is dropped at the next sweep.
            BorgLists.drop(backup.get(InstanceBackupModel.ID));
            return;
        }
        LEDGER.delete(backup);
        WriteOnceFolders.forget(backup, null);
    }

    /**
     * Count-based retention, the managed-database pattern applied per instance: keep
     * the newest N COMPLETE backups, remove older artifacts and rows. Failed rows are
     * kept as evidence (they hold no artifact).
     */
    public void pruneForRetention(int instanceId) {
        pruneForRetention(instanceId, null, null);
    }

    /**
     * The sweep as {@code backupNow} runs it, carrying the target the completed backup used so same-target rows are
     * prunable even when their id cannot be re-resolved ({@link UploadLedger#delete(Row, Integer, StorageAdapter)}).
     *
     * AIDEV-NOTE: each row is deleted without re-asking the BACKUPS capability: it was proven for the instance when the
     * operation was entered, and re-asking per row only made the sweep's {@code catch (Violations)} unable to tell a
     * refusal from an unreachable target. Same reasoning as {@code InstanceSnapshots.deleteAuthorized}.
     */
    private void pruneForRetention(int instanceId, @Nullable Integer currentTargetId,
                                   @Nullable StorageAdapter currentTarget) {
        // A Borg repository's backups are kept by its own keep rule (BorgBackups.keep), never counted here.
        List<Integer> repositories = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find().all()) {
            if (BorgBackups.isBorg(storage)) {
                repositories.add(storage.get(BackupTargetModel.ID));
            }
        }
        // Nor is a found one: it is a person's to delete (FoundBackups).
        Criteria made = InstanceBackupModel.FOUND_AT.isNull();
        RETENTION.sweep(instanceId, null,
            repositories.isEmpty() ? made : Criteria.and(made, InstanceBackupModel.TARGET_ID.notIn(repositories)),
            old -> {
                LEDGER.delete(old, currentTargetId, currentTarget);
                WriteOnceFolders.forget(old, Objects.equals(old.get(InstanceBackupModel.TARGET_ID), currentTargetId)
                    ? currentTarget : null);
            });
    }

    /** The instance backup ledger's columns, for the boot settle and the delete. */
    private static final UploadLedger LEDGER = new UploadLedger(InstanceBackupModel.class, InstanceBackupModel.ID,
        InstanceBackupModel.TARGET_ID, InstanceBackupModel.STATUS, InstanceBackupModel.REMOTE_KEY,
        InstanceBackupModel.ERROR, InstanceBackupModel.SHA256, InstanceBackupModel.CREATED_AT, InstanceBackupModel.UPDATED_AT, "BACKUP");

    /**
     * Boot recovery: settle every backup row a killed controller left {@code uploading} ({@link UploadLedger}), the
     * archive it was writing in place on its storage removed with its key (BackupStorages.delete), and sweep the work
     * folders its backups and restores left ({@link #abandonedWork}). Rows and folders written by this process (the
     * listener binds before this sweep runs) are live operations and are left alone; if this process is killed too,
     * the next boot settles them.
     */
    public static void recoverInterrupted() {
        LEDGER.settleInterrupted();
        List<String> named = namedByUnsettledRestores();
        DatabaseBackups.sweepWork(stagingRoot(), entry -> abandonedWork(entry, named));
        // A Borg backup a stopped Hohenheim left goes on in its helper: followed again, never failed at boot.
        BorgBackups.settleInterrupted();
    }

    /**
     * Judges every backup whose storage stopped answering before it was read back, and removes what failed ones left
     * on a storage that did not answer then ({@link UploadLedger#lookAgain}, {@link UploadLedger#sweepLeftovers}).
     */
    public static void settleSent() {
        LEDGER.lookAgain(new UploadLedger.Looked() {
            @Override
            public void whole(@NonNull Row row) {
                int instanceId = row.get(InstanceBackupModel.INSTANCE_ID);
                History.event(Models.get(InstanceModel.class), instanceId, Change.fact(HohenheimActivityAction.BACKUP,
                    Map.of(HohenheimActivityAction.BACKUP_KEY, row.get(InstanceBackupModel.ID))));
                new InstanceBackups().pruneForRetention(instanceId);
            }

            @Override
            public void lost(@NonNull Row row, @NonNull Microcopy why) {
                History.event(Models.get(InstanceModel.class), row.get(InstanceBackupModel.INSTANCE_ID),
                    Change.fact(HohenheimActivityAction.BACKUP_FAILED,
                        Map.of(HohenheimActivityAction.REASON_KEY, stored(why))));
            }
        });
        LEDGER.sweepLeftovers();
    }

    /** What every backup's staging folder is named by, its app and stamp following. */
    static final String BACKUP_STAGING_PREFIX = "backup-";

    /** What a restore as a new app's work folder is named by, its backup and stamp following. */
    private static final String RESTORE_STAGING_PREFIX = "restore-";

    /** What a restore in place's work folder is named by, its backup and stamp following. */
    private static final String RESTORE_IN_PLACE_STAGING_PREFIX = "restore-in-place-";

    /** @return a restore's work folder, not made yet: {@code prefix}, the backup's id and {@code stamp} */
    private static @NonNull Path restoreStaging(@NonNull Row backup, @Nullable StorageAdapter target,
                                               @NonNull String prefix, @NonNull String stamp) {
        return restoreWork(backup, target).resolve(prefix + backup.get(InstanceBackupModel.ID) + "-" + stamp);
    }

    /**
     * Whether a work folder entry an earlier process left is established as abandoned work of this installation's
     * backups or restores: named as a backup's, or exactly as a restore's ({@link #restoreStaging}), and named by no
     * restore still recorded.
     *
     * AIDEV-NOTE: a positive rule, never a prefix: staging_path also holds an in-place restore's way back
     * ({@code restore-way-back-}, InstanceSnapshots), which a restart puts back from, and moves', copies' and
     * migrations' own folders, each swept by its own owner.
     *
     * @param named the journals of restores still recorded ({@link #namedByUnsettledRestores})
     */
    private static boolean abandonedWork(@NonNull Path entry, @NonNull List<String> named) {
        String name = entry.getFileName().toString();
        if (!name.startsWith(BACKUP_STAGING_PREFIX) && !restoreWorkName(name)) {
            return false;
        }
        String path = entry.toAbsolutePath().toString();
        return named.stream().noneMatch(journal -> journal.contains(path));
    }

    /** @return whether a name is exactly a restore's work folder's: its prefix, a backup's id and a stamp */
    private static boolean restoreWorkName(@NonNull String name) {
        String rest = name.startsWith(RESTORE_IN_PLACE_STAGING_PREFIX)
            ? name.substring(RESTORE_IN_PLACE_STAGING_PREFIX.length())
            : name.startsWith(RESTORE_STAGING_PREFIX) ? name.substring(RESTORE_STAGING_PREFIX.length()) : null;
        int dash = rest == null ? -1 : rest.indexOf('-');
        return dash > 0 && rest.substring(0, dash).chars().allMatch(Character::isDigit)
            && UtcStamp.is(rest.substring(dash + 1));
    }

    /**
     * @return what every app still recording a restore in place or a landing (a restore as a new app) names: its way
     *         back and its journals, read whole, trashed apps included
     */
    private static @NonNull List<String> namedByUnsettledRestores() {
        List<String> named = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().withTrashed().noCache().all()) {
            if (app.get(InstanceModel.RESTORE_SETTLED) != null || Boolean.TRUE.equals(app.get(InstanceModel.LANDING))) {
                named.add(Objects.toString(app.get(InstanceModel.RESTORE_WAY_BACK), "") + "\n"
                    + Objects.toString(app.get(InstanceModel.RESTORE_MADE), "") + "\n"
                    + Objects.toString(app.get(InstanceModel.LANDING_MADE), ""));
            }
        }
        return named;
    }

    /**
     * What a restore lands an app from: a verified archive file, or an archive in a Borg repository read where it
     * lies; the restore itself is one for both (restoreOpened, landRestore, restorePayload).
     */
    private interface Payload {

        /** @return the archive's manifest; for a Borg archive each kept folder's size is Borg's own count */
        @NonNull BackupManifest manifest();

        /** @return whether this Hohenheim made it: only then is a runtime image its manifest names made here */
        boolean trusted();

        /** @return an application's program files by their manifest names, fetched into {@code directory} */
        @NonNull Map<String, Path> application(@NonNull Path directory) throws IOException;

        /**
         * Fills the owner's declared kept folders the archive carries, each made empty first.
         *
         * @param ownerUid the uid every entry is given to, null to keep the captured owners
         * @return the folders it filled
         */
        @NonNull Set<String> landFolders(int ownerId, @NonNull String serverName, @Nullable Integer ownerUid,
                                         @NonNull Path directory) throws IOException;

        /** @return the daemon volumes' tars, none for a Borg archive (it carries folders alone) */
        @NonNull Map<String, Path> volumes(@NonNull Path directory) throws IOException;

        /**
         * @return the bytes a guest held whole writes into its pool (BackupManifest.GuestEntry#restoreBytes over what
         *         Borg lists of it); 0 for any other payload
         */
        long guestBytes();

        /** @return a machine's data disks, none for a Borg archive */
        @NonNull Map<String, Path> disks(@NonNull Path directory) throws IOException;

        /** Lets go of what it holds on the controller. */
        void close();
    }

    /** An archive file retrieved, authenticated and opened in staging. */
    private record ArchivePayload(BackupArchive.@NonNull Opened opened) implements Payload {

        @Override
        public @NonNull BackupManifest manifest() {
            return this.opened.manifest();
        }

        @Override
        public long guestBytes() {
            return 0L;
        }

        @Override
        public boolean trusted() {
            return true;
        }

        @Override
        public @NonNull Map<String, Path> application(@NonNull Path directory) throws IOException {
            return BackupArchive.extractApplication(this.opened, directory);
        }

        @Override
        public @NonNull Set<String> landFolders(int ownerId, @NonNull String serverName, @Nullable Integer ownerUid,
                                                @NonNull Path directory) throws IOException {
            Map<String, Path> tars = BackupArchive.extractHostVolumes(this.opened, directory);
            InstanceVolumes.restoreAll(ownerId, serverName, tars, ownerUid);
            return tars.keySet();
        }

        @Override
        public @NonNull Map<String, Path> volumes(@NonNull Path directory) throws IOException {
            return BackupArchive.extractVolumes(this.opened, directory);
        }

        @Override
        public @NonNull Map<String, Path> disks(@NonNull Path directory) throws IOException {
            return BackupArchive.extractDisks(this.opened, directory);
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(this.opened.zip());
            } catch (IOException ignored) {
                // staging cleanup covers it
            }
        }
    }

    /**
     * An archive checked as it was retrieved into staging, kept encrypted there: its program, daemon volumes and disks
     * kept as files by that check, its kept folders filled from a second read of the copy.
     */
    private record StreamedArchivePayload(BackupArchive.@NonNull Pinned pinned) implements Payload {

        @Override
        public @NonNull BackupManifest manifest() {
            return this.pinned.checked().manifest();
        }

        @Override
        public long guestBytes() {
            return 0L;
        }

        @Override
        public boolean trusted() {
            return true;
        }

        @Override
        public @NonNull Map<String, Path> application(@NonNull Path directory) throws IOException {
            return BackupArchive.takeApplication(this.pinned.checked(), directory);
        }

        /** The new app's folders are no one's yet: a throw here, a failed judgement too, takes the app back. */
        @Override
        public @NonNull Set<String> landFolders(int ownerId, @NonNull String serverName, @Nullable Integer ownerUid,
                                                @NonNull Path directory) throws IOException {
            Map<String, String> entries = BackupArchive.hostVolumeEntries(this.manifest());
            if (entries.isEmpty()) {
                return Set.of();
            }
            try (BackupArchive.Cursor cursor = this.pinned.cursor(BackupKeys.of(keyring()))) {
                InstanceVolumes.fillAll(ownerId, serverName, this.pinned.checked().inOrder(entries), ownerUid,
                    streamedFiller(cursor, entries, ownerUid, false));
                judged(cursor);
            }
            return entries.keySet();
        }

        @Override
        public @NonNull Map<String, Path> volumes(@NonNull Path directory) throws IOException {
            return BackupArchive.takeVolumes(this.pinned.checked(), directory);
        }

        @Override
        public @NonNull Map<String, Path> disks(@NonNull Path directory) throws IOException {
            return BackupArchive.takeDisks(this.pinned.checked(), directory);
        }

        @Override
        public void close() {
            // Its copy and kept files lie in the restore's staging, which the restore removes; a stored file held
            // where it lies is let go.
            this.pinned.close();
        }
    }

    /** A Borg archive read where it lies: its manifest and sizes read, each folder fetched by a helper of its own. */
    private record RepositoryPayload(BorgRestores.@NonNull Opened opened) implements Payload {

        @Override
        public @NonNull BackupManifest manifest() {
            return this.opened.manifest();
        }

        @Override
        public boolean trusted() {
            return !this.opened.found();
        }

        @Override
        public long guestBytes() {
            return this.opened.restoreBytes();
        }

        @Override
        public @NonNull Map<String, Path> application(@NonNull Path directory) throws IOException {
            return BorgRestores.application(this.opened, directory, InstanceSnapshots.maxArchiveBytes());
        }

        @Override
        public @NonNull Set<String> landFolders(int ownerId, @NonNull String serverName, @Nullable Integer ownerUid,
                                                @NonNull Path directory) {
            Set<String> names = new LinkedHashSet<>();
            this.opened.manifest().hostVolumes().forEach(volume -> names.add(volume.declaration().name()));
            InstanceVolumes.fillAll(ownerId, serverName, names, ownerUid,
                BorgRestores.filler(this.opened, ownerId, serverName, ownerUid));
            return names;
        }

        @Override
        public @NonNull Map<String, Path> volumes(@NonNull Path directory) {
            return Map.of();
        }

        @Override
        public @NonNull Map<String, Path> disks(@NonNull Path directory) {
            return Map.of();
        }

        @Override
        public void close() {
            // Nothing of it lies on the controller but what the restore's staging holds.
        }
    }

    // -- internals ------------------------------------------------------------

    /** Persist what the upload staged on its row; a row deleted during the upload has nothing left to settle. */
    private static void publish(@NonNull Row backup) {
        Models.get(InstanceBackupModel.class).saveWrittenUnlessGone(backup);
    }

    private static Row requireRow(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null) {
            throw new IllegalStateException("Instance is absent");
        }
        return row;
    }

    /** @return the application's kept folders by name to their mount path: what its backup captures and restores */
    private static Map<String, String> applicationVolumes(int applicationId) {
        Map<String, String> volumes = new LinkedHashMap<>();
        for (Row volume : InstanceVolumes.keptFor(applicationId)) {
            volumes.put(volume.get(InstanceVolumeModel.NAME),
                volume.get(InstanceVolumeModel.CONTAINER_PATH));
        }
        return volumes;
    }

    /**
     * A serving image must never be paired with unapplied authored credentials/defaults.
     *
     * AIDEV-NOTE: a backup is the image that serves beside the app's settings, variables and attachments as its record
     * holds them, and a restore as a new app starts the one with the other: a start command, port, limit, password or
     * file the image never ran with would make an app that does not come up, or one other than the app backed up. So
     * whatever somebody changed of what reaches the app refuses it, named in the refusal and never by its value. What
     * Hohenheim moved by itself is none of that, the version of a built-in runtime image first of all (the image that
     * serves is archived whole), nor is a database's own record: only the variables it gives the app count.
     *
     * @return the source the serving release was made from
     */
    private static ReleaseEngine.@NonNull SourceIdentity requireCoherentApplication(Row owner, Resolved serving) {
        ReleaseEngine.SourceIdentity desired = servingSource(owner, serving.row());
        if (desired == null) {
            // Nothing need differ: it serves an image, or a build of a repository its record names no longer.
            throw HohenheimViolations.instanceRefusal("instance_backup_no_program", owner, null);
        }
        ReleaseComparison compared = ReleaseComparison.of(owner, serving.row(), desired);
        ReleaseEngine.SourceIdentity made = compared.made();
        if (made == null) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_backup_release_differs", owner,
                null).withArg("differences", Microcopy.list(compared.differences())));
        }
        made.recordAsMade(serving.row());
        return made;
    }

    /**
     * Refuses while the daemon still runs another version of the app than the one that serves, one its drain could not
     * stop: its folders could then hold what either of them writes.
     *
     * @throws Violations {@code instance_backup_former_runs}
     */
    private void requireOneVersionRuns(@NonNull Row owner, @NonNull Resolved serving) {
        for (Row release : ApplicationReleases.ownedInstances(owner.get(InstanceModel.ID))) {
            if (!Objects.equals(release.get(InstanceModel.ID), serving.row().get(InstanceModel.ID))
                    && this.instances.liveStatus(release.get(InstanceModel.ID)).running()) {
                throw HohenheimViolations.instanceRefusal("instance_backup_former_runs", owner, null);
            }
        }
    }

    /**
     * @return the source an application's backup or move judges its serving release by: its configuration over the
     *         artifact, or for an app built from its repository the commit, that release serves; null while neither
     *         serves it
     */
    public static ReleaseEngine.@Nullable SourceIdentity servingSource(@NonNull Row owner, @NonNull Row serving) {
        int applicationId = owner.get(InstanceModel.ID);
        Map<String, Object> servingSettings = RawValues.map(serving.get(InstanceModel.SETTINGS));
        Path artifact = ArtifactDeploys.servingArtifact(applicationId);
        Map<String, Object> overrides = new LinkedHashMap<>();
        if (artifact != null) {
            overrides.putAll(ArtifactDeploys.sourceOverrides(applicationId));
            // Keep the canonical artifact builder facts, but judge the SERVING source.
            // A code-only rollback changes the forward pointer without changing config.
            overrides.put("artifact_path", artifact.toAbsolutePath().toString());
        } else if (!sourceUnreproducible(owner)) {
            return null;
        }
        // A build of its repository records the commit it checked out over the same configuration (its checkout's
        // folder is no part of the source identity).
        overrides.put("commit_sha", servingSettings.get("commit_sha"));
        return ReleaseEngine.sourceIdentity(applicationId, ApplicationReleases.resolvedSettings(owner, overrides));
    }

    /**
     * Captures an application's source and the image its serving release runs: the uploaded artifact it was laid over,
     * or, for an app built from its repository (only a move captures one), the commit that image was built of.
     *
     * @param made the source the serving release was made from, which names the runtime image that serves
     */
    private BackupManifest.ApplicationEntry captureApplication(Row owner, Resolved serving,
            ReleaseEngine.@NonNull SourceIdentity made, ImageIdentity image, Path staging,
            Map<String, Path> files) throws IOException {
        int appId = owner.get(InstanceModel.ID);
        Path applicationDirectory = Files.createDirectories(staging.resolve("application"));
        Map<String, Object> servingSettings = RawValues.map(serving.row().get(InstanceModel.SETTINGS));
        // What serves decides, as servingSource judges it: an uploaded artifact when one serves, else its repository.
        Path served = ArtifactDeploys.servingArtifact(appId);
        boolean built = served == null && sourceUnreproducible(owner);
        String commit = built ? RawValues.trimmed(servingSettings.get("commit_sha")) : null;
        if (built && (commit == null || commit.isEmpty())) {
            throw new IOException("The serving release names no commit it was built of");
        }
        Path accepted = built ? null : served;
        if (!built && (accepted == null || !Files.isRegularFile(accepted))) {
            throw new IOException("Application has no accepted immutable uploaded artifact");
        }
        String digest = accepted == null ? null : BackupArchive.sha256Of(accepted);
        if (digest != null && !digest.equals(servingSettings.get("commit_sha"))) {
            throw new IOException("Accepted artifact is not the serving release source;"
                + " backup refuses a source/runtime mismatch");
        }
        BackupManifest.PayloadEntry source = null;
        if (accepted != null) {
            if (Files.size(accepted) > InstanceSnapshots.maxArchiveBytes()) {
                throw new IOException("Application artifact exceeds the backup payload limit");
            }
            Path artifact = applicationDirectory.resolve("artifact.jar");
            Files.copy(accepted, artifact);
            if (!digest.equals(BackupArchive.sha256Of(artifact))) {
                throw new IOException("Accepted artifact changed during backup capture");
            }
            files.put(BackupArchive.APPLICATION_PREFIX + "artifact.jar", artifact);
            source = new BackupManifest.PayloadEntry("artifact.jar", digest, Files.size(artifact));
        }
        if (!ImageIds.isImageId(image.id())) {
            throw new IOException("Serving application has no immutable runtime image identity");
        }
        Path imageTar = applicationDirectory.resolve("runtime-image.tar");
        new HostService().clientFor(serving.serverId())
            .saveImage(image.id(), imageTar, InstanceSnapshots.maxArchiveBytes());
        files.put(BackupArchive.APPLICATION_PREFIX + "runtime-image.tar", imageTar);
        List<BackupManifest.VolumeDeclaration> declarations = new ArrayList<>();
        for (Row volume : InstanceVolumes.keptFor(appId)) {
            declarations.add(declarationOf(volume));
        }
        Map<String, Object> runtime = built && owner.get(InstanceModel.RUNTIME_IMAGE_ID) == null ? null
            : runtimeIdentity(RuntimeImages.declaredBy(owner));
        if (runtime != null) {
            // The version that serves, never the one the image's row was moved to since.
            runtime.put("docker_image", made.runtimeImageReference());
        }
        return new BackupManifest.ApplicationEntry(runtime, source,
            new BackupManifest.PayloadEntry("runtime-image.tar", BackupArchive.sha256Of(imageTar),
                Files.size(imageTar)), List.copyOf(declarations), commit, made.runtimeImageRecipe());
    }


    private static Map<String, Object> runtimeIdentity(Row image) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("name", image.get(RuntimeImageModel.NAME));
        identity.put("docker_image", image.get(RuntimeImageModel.DOCKER_IMAGE));
        identity.put("incus_image", image.get(RuntimeImageModel.INCUS_IMAGE));
        identity.put("build_context", image.get(RuntimeImageModel.BUILD_CONTEXT));
        identity.put("default_command", image.get(RuntimeImageModel.DEFAULT_COMMAND));
        identity.put("default_port", image.get(RuntimeImageModel.DEFAULT_PORT));
        identity.put("default_build_command", image.get(RuntimeImageModel.DEFAULT_BUILD_COMMAND));
        identity.put("workdir", image.get(RuntimeImageModel.WORKDIR));
        identity.put("shell", image.get(RuntimeImageModel.SHELL));
        identity.put("uid_mode", image.get(RuntimeImageModel.UID_MODE));
        return identity;
    }

    /**
     * @param mayMake whether an image this controller lacks by that name is made from the identity: never from an
     *                archive no row of this Hohenheim made, whose identity would name what runs
     */
    private static int bindRuntimeImage(Map<String, Object> identity, boolean mayMake) {
        String name = (String) identity.get("name");
        Row image = Models.get(RuntimeImageModel.class).findByName(name);
        if (image == null && !mayMake) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_restore_runtime_image_unknown")
                .withArg("image", String.valueOf(name)));
        }
        if (image == null) {
            image = Models.get(RuntimeImageModel.class).createEmptyRow();
            image.set(RuntimeImageModel.NAME, name);
            image.set(RuntimeImageModel.DOCKER_IMAGE, (String) identity.get("docker_image"));
            image.set(RuntimeImageModel.INCUS_IMAGE, (String) identity.get("incus_image"));
            image.set(RuntimeImageModel.BUILD_CONTEXT, (String) identity.get("build_context"));
            image.set(RuntimeImageModel.DEFAULT_COMMAND, (String) identity.get("default_command"));
            image.set(RuntimeImageModel.DEFAULT_PORT, identity.get("default_port") instanceof Number n
                ? n.intValue() : null);
            image.set(RuntimeImageModel.DEFAULT_BUILD_COMMAND, (String) identity.get("default_build_command"));
            image.set(RuntimeImageModel.WORKDIR, (String) identity.get("workdir"));
            image.set(RuntimeImageModel.SHELL, (String) identity.get("shell"));
            image.set(RuntimeImageModel.UID_MODE, (String) identity.get("uid_mode"));
            Models.get(RuntimeImageModel.class).save(image);
        }
        if (differs(identity, image)) {
            throw new IllegalStateException("Runtime image '" + name
                + "' differs from the backup or is disabled; refusing numerical-id rebinding");
        }
        return image.get(RuntimeImageModel.ID);
    }

    /**
     * AIDEV-NOTE: an application restored here runs the image its archive carries, and its next deploy, as a
     * workspace's, takes the version here, so another version of a built-in is the same image (RuntimeImages.isNamedBy).
     * Judged by the whole reference, every backup made before a built-in's new tag could never be restored as a new app
     * (java-25-browsing and java-25-media, 2026-12-24).
     *
     * @return whether this controller's image of an archive's runtime image name is another one, or disabled
     */
    private static boolean differs(@NonNull Map<String, Object> identity, @NonNull Row image) {
        Map<String, Object> archived = new LinkedHashMap<>(identity);
        Map<String, Object> here = runtimeIdentity(image);
        if (RuntimeImages.isNamedBy(image, archived.get("docker_image"))) {
            archived.put("docker_image", here.get("docker_image"));
        }
        return !archived.equals(here) || !Boolean.TRUE.equals(image.get(RuntimeImageModel.ENABLED));
    }

    private static void requireApplicationInventory(BackupManifest manifest) {
        BackupManifest.ApplicationEntry app = manifest.application();
        if (app == null || manifest.profile() == null
                || !BackupManifest.PAYLOAD_VOLUME_TARS.equals(manifest.payload())
                    && !BackupManifest.PAYLOAD_BORG_ARCHIVE.equals(manifest.payload())
                || !ImageIds.isImageId(manifest.imageId())) {
            throw new IllegalStateException("Application backup lacks recoverable source/image inventory");
        }
        Map<String, String> declared = new LinkedHashMap<>();
        for (BackupManifest.VolumeDeclaration volume : app.declarations()) {
            declared.put(volume.name(), volume.containerPath());
        }
        Map<String, String> captured = new LinkedHashMap<>();
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            captured.put(volume.name(), volume.containerPath());
        }
        // A backup of this build carries them as host volumes, held at one instant on the app's server.
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            captured.put(volume.declaration().name(), volume.declaration().containerPath());
        }
        if (!declared.equals(captured)) {
            throw new IllegalStateException("Application backup volume declarations and payloads differ");
        }
    }

    /**
     * What a backup's manifest and summary say of the app beside its payloads, as the app stood at its capture.
     *
     * @param manifest  the manifest without any payload
     * @param areas     the carried area of each kept folder by the folder's name; one on no named area is absent
     * @param databases the databases the app used, as a backup's summary keeps them
     */
    private record AppFacts(@NonNull BackupManifest manifest, @NonNull Map<String, String> areas,
                            @NonNull List<Map<String, Object>> databases) {
    }

    /** Reads an app's facts for its backup; the caller holds the app's claim. */
    private static @NonNull AppFacts appFacts(@NonNull Row owner, @NonNull ImageIdentity image, @NonNull String payload,
                                              BackupManifest.@Nullable ApplicationEntry application) {
        int instanceId = owner.get(InstanceModel.ID);
        Map<String, String> areas = new HashMap<>();
        for (Row volume : InstanceVolumes.keptFor(instanceId)) {
            String area = volume.get(InstanceVolumeModel.NAME) == null ? null : InstanceVolumes.carriedAreaOf(volume);
            if (area != null) {
                areas.put(volume.get(InstanceVolumeModel.NAME), area);
            }
        }
        return new AppFacts(manifestOf(owner, image, payload, List.of(), List.of(), List.of(), application, List.of()),
            areas, RestoreWaits.summaryOf(instanceId));
    }

    /**
     * @param streamed what each payload read straight into the archive was, by its entry; every other payload is
     *                 checksummed from its staged file
     */
    private static @NonNull BackupManifest buildManifest(
            @NonNull AppFacts facts,
            @NonNull List<VolumeSnapshotSupport.CapturedVolume> captured,
            @NonNull List<NativeSnapshotSupport.ExportedDisk> exportedDisks,
            @NonNull List<InstanceVolumes.Archived> archivedHostVolumes,
            @NonNull List<SharedFolders.ArchivedFolder> archivedFolders,
            @NonNull Map<String, BackupArchive.Written> streamed) throws IOException {
        List<BackupManifest.VolumeEntry> volumes = new ArrayList<>();
        for (VolumeSnapshotSupport.CapturedVolume volume : captured) {
            volumes.add(new BackupManifest.VolumeEntry(volume.name(), volume.containerPath(),
                volume.file().getFileName().toString(),
                BackupArchive.sha256Of(volume.file()), volume.size()));
        }
        List<BackupManifest.DiskEntry> disks = new ArrayList<>();
        for (NativeSnapshotSupport.ExportedDisk disk : exportedDisks) {
            disks.add(new BackupManifest.DiskEntry(disk.device(), disk.sizeGb(), new BackupManifest.PayloadEntry(
                disk.file().getFileName().toString(), BackupArchive.sha256Of(disk.file()), disk.size())));
        }
        List<BackupManifest.HostVolumeEntry> hostVolumes = new ArrayList<>();
        for (InstanceVolumes.Archived volume : archivedHostVolumes) {
            hostVolumes.add(new BackupManifest.HostVolumeEntry(
                new BackupManifest.VolumeDeclaration(volume.name(), volume.containerPath(), volume.quotaBytes(),
                    volume.exclusive(), volume.inPlace(), volume.managed(),
                    facts.areas().get(volume.name())),
                payloadEntry(BackupArchive.HOST_VOLUME_PREFIX, volume.file(), volume.size(), streamed)));
        }
        List<BackupManifest.FolderEntry> folders = new ArrayList<>();
        for (SharedFolders.ArchivedFolder folder : archivedFolders) {
            folders.add(new BackupManifest.FolderEntry(folder.name(), folder.quotaBytes(), folder.group(),
                folder.uses(), payloadEntry(BackupArchive.FOLDER_PREFIX, folder.file(), folder.size(), streamed),
                folder.usedBytes()));
        }
        return facts.manifest().withPayloads(volumes, disks, hostVolumes).withFolders(folders);
    }

    /** @return a payload's manifest entry: as it was streamed under {@code prefix} and its name, else its file's */
    private static BackupManifest.@NonNull PayloadEntry payloadEntry(
            @NonNull String prefix, @NonNull Path file, long size,
            @NonNull Map<String, BackupArchive.Written> streamed) throws IOException {
        String name = file.getFileName().toString();
        BackupArchive.Written written = streamed.get(prefix + name);
        return written != null ? new BackupManifest.PayloadEntry(name, written.sha256(), written.size())
            : new BackupManifest.PayloadEntry(name, BackupArchive.sha256Of(file), size);
    }

    /** @return the manifest of a capture whose payload entries are known, written by its storage's lane */
    private static @NonNull BackupManifest manifestOf(@NonNull Row owner, @NonNull ImageIdentity image,
                                                      @NonNull String payload,
                                                      @NonNull List<BackupManifest.VolumeEntry> volumes,
                                                      @NonNull List<BackupManifest.DiskEntry> disks,
                                                      @NonNull List<BackupManifest.HostVolumeEntry> hostVolumes,
                                                      BackupManifest.@Nullable ApplicationEntry application,
                                                      @NonNull List<BackupManifest.FolderEntry> folders) {
        int instanceId = owner.get(InstanceModel.ID);
        Set<String> subjects = HohenheimAccess.manageSubjectsOf(InstanceModel.MODEL_ID, instanceId);
        String ownership = subjects != null ? HohenheimAccess.packSubjects(subjects) : "";
        Map<String, Object> settings = RawValues.map(owner.get(InstanceModel.SETTINGS));
        Integer containerPort = settings.get("container_port") instanceof Number port
            ? port.intValue() : null;
        return new BackupManifest(BackupManifest.writtenAs(!folders.isEmpty()), Now.instant().toString(),
            HostPreflight.controllerVersion(),
            String.valueOf((Object) owner.get(InstanceModel.NAME)),
            String.valueOf((Object) owner.get(InstanceModel.KIND)),
            payload, settings, image.reference(), image.id(), InstanceDevices.installMediaOf(instanceId),
            InstanceDevices.extraNicsOf(instanceId), ownership,
            containerPort,
            "tcp", volumes, disks, hostVolumes, profileOf(owner, instanceId), application)
            .withFolders(folders).withNotKept(notKeptOf(instanceId));
    }

    /**
     * Holds the app's kept folders for its backup: at the places a Borg backup journaled, else as a snapshot holds
     * them.
     */
    private static InstanceVolumes.@NonNull Held holdFolders(@NonNull Attempt attempt, int instanceId,
                                                             @NonNull String serverName) {
        if (attempt.begun == null) {
            return InstanceVolumes.hold(instanceId, serverName);
        }
        attempt.heldAt = Now.instant();
        InstanceVolumes.Held held = new InstanceVolumes.Held();
        try {
            held.takePlanned(attempt.begun.volumes());
        } catch (RuntimeException unheld) {
            held.close();
            throw unheld;
        }
        return held;
    }

    /**
     * Removes the backup holds of a guest that an earlier run left: a hold whose row is gone or no longer sending. One
     * whose row still sends (it may be read now), or cannot be read, is left as it is.
     *
     * @throws IOException when the guest's snapshots cannot be listed or one cannot be removed
     */
    static void sweepGuestHolds(@NonNull NativeSnapshotSupport support, @NonNull InstanceSpec spec)
            throws IOException {
        for (String name : support.backupHolds(spec)) {
            Integer backupId = NativeSnapshotSupport.backupOfHold(name);
            if (backupId == null) {
                continue;
            }
            Row row;
            try {
                row = Models.get(InstanceBackupModel.class).find().noCache()
                    .where(InstanceBackupModel.ID.eq(backupId)).first();
            } catch (RuntimeException unread) {
                Blast.log("BACKUP: the row of hold", name, "of", spec.handle(), "was not read; the hold is left -",
                    unread.getMessage());
                continue;
            }
            if (row == null || !InstanceBackupModel.STATUS_UPLOADING.equals(row.get(InstanceBackupModel.STATUS))) {
                support.releaseBackupHold(spec, name);
            }
        }
    }

    /**
     * Releases a guest's backup hold by its name ({@link NativeSnapshotSupport#backupHoldName}).
     *
     * @throws IOException when the app is no guest held whole or its daemon cannot remove the hold
     */
    public static void releaseGuestHold(int instanceId, @NonNull String name) throws IOException {
        Resolved resolved = new InstanceService().resolve(instanceId);
        if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
            throw new IOException("Instance " + instanceId + " is no guest whose hold " + name + " could be released");
        }
        support.releaseBackupHold(resolved.spec(), name);
    }

    /**
     * Whether a bind source is a folder of a guest's own backup hold under {@code label}: the hold of the row the
     * label names, which must be this guest's and still sending, its folders recomputed from the guest's definition
     * ({@link NativeSnapshotSupport#backupHoldOf}), never taken from the caller.
     *
     * AIDEV-NOTE: the one permit for a bind outside the volume roots, asked by the bind guard
     * (ContainerHardening.refuseEscapes) for a container labelled with the hold it reads (a Borg helper); such a
     * bind is read only, which the guard requires. Anything it cannot read answers false.
     */
    public static boolean isHeldGuestOf(@NonNull String source, int instanceId, @NonNull String label) {
        Integer backupId = BorgBackups.backupOfLabel(label);
        if (backupId == null) {
            return false;
        }
        try {
            Row backup = Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.ID.eq(backupId)).first();
            if (backup == null || !Integer.valueOf(instanceId).equals(backup.get(InstanceBackupModel.INSTANCE_ID))
                    || !InstanceBackupModel.STATUS_UPLOADING.equals(backup.get(InstanceBackupModel.STATUS))) {
                return false;
            }
            Resolved resolved = new InstanceService().resolve(instanceId);
            return resolved.runtime() instanceof NativeSnapshotSupport support && support.backupHoldOf(
                resolved.spec(), NativeSnapshotSupport.backupHoldName(backupId)).folders().contains(source);
        } catch (IOException | RuntimeException unjudged) {
            return false;
        }
    }

    /**
     * Whether a volume mount's source is one of the app's own Docker volumes that the row {@code label} names sends:
     * that row must be this app's and still sending, and the name one its definition's volumes materialize as
     * ({@link VolumeSnapshotSupport#daemonVolumeNames}), recomputed, never taken from the caller.
     *
     * AIDEV-NOTE: asked by the bind guard (ContainerHardening.refuseEscapes) for a read-only volume mount of a container
     * labelled with the hold it reads (a Borg helper sending a container stopped for its volumes). Anything it cannot
     * read answers false.
     */
    public static boolean isOwnDockerVolumeOf(@NonNull String source, int instanceId, @NonNull String label) {
        Integer backupId = BorgBackups.backupOfLabel(label);
        if (backupId == null) {
            return false;
        }
        try {
            Row backup = Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.ID.eq(backupId)).first();
            if (backup == null || !Integer.valueOf(instanceId).equals(backup.get(InstanceBackupModel.INSTANCE_ID))
                    || !InstanceBackupModel.STATUS_UPLOADING.equals(backup.get(InstanceBackupModel.STATUS))
                    || !BackupManifest.PAYLOAD_BORG_VOLUMES.equals(RawValues.map((Object) backup.get(
                        InstanceBackupModel.SUMMARY)).get(BackupManifest.PAYLOAD_KEY))) {
                Blast.log("BORG: volume", source, "refused: backup", backupId, "of app", instanceId, "is",
                    backup == null ? "not there" : backup.get(InstanceBackupModel.STATUS));
                return false;
            }
            Resolved resolved = new InstanceService().resolve(instanceId);
            Map<String, String> named = resolved.runtime() instanceof VolumeSnapshotSupport support
                ? support.daemonVolumeNames(resolved.spec(), InstanceSnapshots.logicalVolumes(resolved)) : Map.of();
            if (!named.containsValue(source)) {
                Blast.log("BORG: volume", source, "refused: app", instanceId, "names", List.copyOf(named.values()));
            }
            return named.containsValue(source);
        } catch (IOException | RuntimeException unjudged) {
            // Said, since a refusal here stops a backup: what could not be read is the operator's to see.
            Blast.log("BORG: volume", source, "of app", instanceId, "not judged -", unjudged.toString());
            return false;
        }
    }

    /**
     * Whether a bind source is the folder of a guest a restore fills: the guest {@code handle} of the record, which
     * must be that record's own and restoring, its folder recomputed from its daemon, which must say it is stopped
     * ({@link NativeSnapshotSupport#guestFolder}), never taken from the caller.
     *
     * AIDEV-NOTE: the one permit for a WRITABLE bind outside the volume roots, asked by the bind guard
     * (ContainerHardening.refuseEscapes) for a helper labelled with the guest it fills. Anything it cannot read
     * answers false.
     */
    public static boolean isFillableGuestOf(@NonNull String source, int instanceId, @NonNull String handle) {
        try {
            Row stored = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId))
                .first();
            if (stored == null) {
                return false;
            }
            Resolved resolved = new InstanceService().resolve(instanceId);
            if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
                return false;
            }
            InstanceSpec filled;
            if (handle.equals(resolved.spec().handle())
                    && InstanceModel.STATUS_RESTORING.equals(stored.get(InstanceModel.STATUS))) {
                filled = resolved.spec();
            } else if (stored.get(InstanceModel.RESTORE_SETTLED) != null
                    && handle.equals(InstanceSnapshots.Journal.of(stored).standIn())
                    && handle.equals(NativeSnapshotSupport.standInOf(resolved.spec()).handle())) {
                filled = NativeSnapshotSupport.standInOf(resolved.spec());
            } else {
                return false;
            }
            // A machine's helper writes its new data disks' folders too, recomputed from the same definition.
            NativeSnapshotSupport.GuestFolder folder = support.guestFolder(filled);
            return folder.stopped() && (folder.folder().equals(source) || folder.disks().containsValue(source));
        } catch (IOException | RuntimeException unjudged) {
            return false;
        }
    }

    /**
     * Whether a Docker volume is one a restore fills for the app {@code instanceId}, mounted where its filler puts a
     * volume of the archive ({@code /volumes/<position>}): a NEW app's, that record restoring and the volume noted as
     * made by its landing; or one an in-place restore of that app fills beside its own, the restore recorded and the
     * volume noted in its journal (InstanceSnapshots.filledBesideOf). Either way named after one the record's
     * definition materializes as ({@link VolumeSnapshotSupport#daemonVolumeNames}), recomputed, never taken from the
     * caller.
     *
     * AIDEV-NOTE: the one permit for a WRITABLE Docker volume mount, asked by the bind guard
     * (ContainerHardening.refuseEscapes) for a helper labelled as filling volumes. Anything it cannot read answers
     * false.
     *
     * @param target where the helper mounts it, as its create asks
     */
    public static boolean isFillableVolumeOf(@NonNull String source, @Nullable Object target, int instanceId) {
        if (!(target instanceof String at) || !at.trim().matches("/" + BackupArchive.VOLUME_PREFIX + "[0-9]+")) {
            Blast.log("BORG: volume", source, "refused for filling: it would be mounted at", target);
            return false;
        }
        try {
            Row stored = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId))
                .first();
            boolean landing = stored != null && InstanceModel.STATUS_RESTORING.equals(stored.get(InstanceModel.STATUS))
                && LandingJournal.notesVolume(stored, source);
            String beside = stored != null && !landing && stored.get(InstanceModel.RESTORE_SETTLED) != null
                ? InstanceSnapshots.filledBesideOf(stored, source) : null;
            if (!landing && beside == null) {
                Blast.log("BORG: volume", source, "refused for filling: app", instanceId, "is not restoring it");
                return false;
            }
            Resolved resolved = new InstanceService().resolve(instanceId);
            return resolved.runtime() instanceof VolumeSnapshotSupport support && support.daemonVolumeNames(
                resolved.spec(), InstanceSnapshots.logicalVolumes(resolved)).containsValue(landing ? source : beside);
        } catch (IOException | RuntimeException unjudged) {
            Blast.log("BORG: volume", source, "of app", instanceId, "not judged for filling -", unjudged.toString());
            return false;
        }
    }

    /**
     * A guest held whole for a repository, as its manifest and its helper's binds take it.
     *
     * @param hold       where its hold lies on its server
     * @param facts      what was read of it before
     * @param rootDiskGb the root size its record declares, null for none
     */
    private record Guest(NativeSnapshotSupport.@NonNull BackupHold hold,
                         NativeSnapshotSupport.@NonNull GuestFacts facts, @Nullable Integer rootDiskGb) {
    }

    /**
     * A container's Docker volumes read by name for a repository, the app stopped.
     *
     * @param logical each logical volume to its path inside the container, in the definition's order
     * @param named   each daemon volume name to where its helper binds it, {@code /volumes/<position>} in that order
     */
    private record BorgVolumes(@NonNull Map<String, String> logical, @NonNull Map<String, String> named) {
    }

    /** Where a guest's hold is bound inside its backup's helper, the archive's {@code guest/}. */
    private static final String GUEST_BOUND = "/guest";

    /**
     * Ends a Borg backup's capture inside the claim: the folders the app owns held too, its manifest written with
     * each folder as the archive will carry it, and everything the sending needs handed over; nothing is archived.
     * A guest held whole is bound at {@code /guest}, each data disk at {@code /disks/<position>}, each Docker volume by
     * its daemon name at {@code /volumes/<position>}: no device or volume name becomes a path.
     *
     * @param guest   the guest held whole, null for an app whose folders are what it keeps
     * @param volumes the container's Docker volumes read by name while it stands stopped, null for none
     * @return the backup's row id, still UPLOADING
     * @throws Violations naming the failure, its row FAILED and its copies and hold removed
     */
    private int handOverToRepository(@NonNull Attempt attempt, int instanceId, @NonNull Row owner,
                                     @NonNull ImageIdentity image,
                                     BackupManifest.@Nullable ApplicationEntry applicationEntry,
                                     @NonNull Map<String, Path> applicationFiles, @NonNull Path staging,
                                     @NonNull Instant started, SnapshotInstant.@Nullable Taken taken,
                                     @Nullable Guest guest, @Nullable BorgVolumes volumes) {
        BorgBackups.Begun begun = Objects.requireNonNull(attempt.begun, "a Borg backup's row was begun");
        InstanceVolumes.Held held = attempt.held != null ? attempt.held : new InstanceVolumes.Held();
        attempt.held = held;
        Instant heldAt = attempt.heldAt != null ? attempt.heldAt : Now.instant();
        try {
            // The app's own folders, each held now from a copy of its own: no computer and not the app stops for them.
            held.takePlanned(begun.folders());
            Map<String, String> binds = new LinkedHashMap<>();
            List<BackupManifest.GuestDisk> guestDisks = new ArrayList<>();
            if (guest != null) {
                binds.put(guest.hold().guest(), GUEST_BOUND);
                for (NativeSnapshotSupport.HeldDisk disk : guest.hold().disks()) {
                    guestDisks.add(new BackupManifest.GuestDisk(disk.device(), disk.sizeGb()));
                    binds.put(disk.folder(), "/disks/" + guestDisks.size());
                }
            }
            // What the folders hold, unknown (null) once one of them cannot say: never counted as zero.
            Long dataBytes = 0L;
            List<BackupManifest.HostVolumeEntry> hostVolumes = new ArrayList<>();
            for (InstanceVolumes.Planned volume : begun.volumes()) {
                String name = volume.row().get(InstanceVolumeModel.NAME);
                long used = volume.operations().usage(volume.copyPath());
                dataBytes = used < 0 || dataBytes == null ? null : Long.valueOf(dataBytes + used);
                binds.put(volume.copyPath(), "/data/" + name);
                hostVolumes.add(new BackupManifest.HostVolumeEntry(declarationOf(volume.row()),
                    new BackupManifest.PayloadEntry(name, "", used < 0 ? null : Long.valueOf(used))));
            }
            List<Row> folderRows = new ArrayList<>();
            begun.folders().forEach(folder -> folderRows.add(folder.row()));
            Map<Integer, List<BackupManifest.FolderUse>> uses = SharedFolders.usesOf(folderRows);
            List<BackupManifest.FolderEntry> folders = new ArrayList<>();
            for (InstanceVolumes.Planned folder : begun.folders()) {
                Row row = folder.row();
                String name = SharedFolders.backupNameOf(row);
                Long used = SharedFolders.usedBytesOf(row);
                dataBytes = used == null || used < 0 || dataBytes == null ? null : Long.valueOf(dataBytes + used);
                binds.put(folder.copyPath(), "/shared/" + name);
                folders.add(new BackupManifest.FolderEntry(name, SharedFolders.limitOfFolder(row),
                    row.get(SharedFolderModel.GROUP_ID), uses.getOrDefault((Integer) row.get(SharedFolderModel.ID),
                    List.of()), new BackupManifest.PayloadEntry(name, "", used == null || used < 0 ? null : used),
                    used));
            }
            List<BackupManifest.VolumeEntry> volumeEntries = new ArrayList<>();
            if (volumes != null) {
                for (Map.Entry<String, String> volume : volumes.logical().entrySet()) {
                    volumeEntries.add(new BackupManifest.VolumeEntry(volume.getKey(), volume.getValue(),
                        String.valueOf(volumeEntries.size() + 1), "", -1));
                }
            }
            BackupManifest manifest = manifestOf(owner, image, guest != null ? BackupManifest.PAYLOAD_BORG_GUEST
                : volumes != null ? BackupManifest.PAYLOAD_BORG_VOLUMES : BackupManifest.PAYLOAD_BORG_ARCHIVE,
                volumeEntries, List.of(), hostVolumes, applicationEntry, folders);
            // A machine's state files as its helper finds them in the bound hold before Borg reads it, null for a
            // container: their check is the sending's first step, and the manifest names exactly them.
            List<String> machineState = null;
            if (guest != null) {
                boolean machine = guest.facts().machine();
                Long rootBytes = null;
                BorgBackups.HeldBytes images = null;
                if (machine) {
                    machineState = new ArrayList<>();
                    for (String file : guest.facts().stateFiles()) {
                        machineState.add(GUEST_BOUND + "/" + file);
                    }
                    rootBytes = guest.facts().disks().isEmpty() ? null : guest.facts().disks().get(0).bytes();
                    images = rootBytes == null ? null : writtenBytes(attempt, instanceId, begun, binds, guest);
                }
                manifest = manifest.withGuest(new BackupManifest.GuestEntry(machine
                    ? BackupManifest.GuestEntry.TYPE_MACHINE : BackupManifest.GuestEntry.TYPE_CONTAINER,
                    guest.facts().pool(), guest.facts().poolDriver(), guest.rootDiskGb(), guest.facts().idmap(),
                    List.copyOf(guestDisks), rootBytes, machine ? BorgBackups.MACHINE_CHUNKER : null,
                    guest.facts().stateFiles(), images == null ? null : images.written(),
                    images == null ? null : images.lengths()));
            }
            Files.createDirectories(staging);
            Path written = staging.resolve("manifest.json");
            Files.writeString(written, new Dry().toJson(manifest.toMap()));
            Map<String, Path> files = new LinkedHashMap<>();
            files.put(BackupManifest.BORG_MANIFEST_PATH, written);
            applicationFiles.forEach((name, file) -> files.put("hohenheim/" + name, file));
            Map<String, Object> summary = new LinkedHashMap<>(manifest.toSummary());
            if (dataBytes == null) {
                // The manifest sums its entries' sizes, an unknown one as zero: unknown stays unknown here.
                summary.remove(InstanceBackupModel.SUMMARY_FOLDER_BYTES);
            }
            if (taken != null) {
                taken.into(summary);
                // The answer of every surface says how the app was held still for it, as the backup's read does.
                OperationTold.tell(taken.words());
            }
            // The databases it uses now: a Borg backup holds none of them (module 5), and its read names them.
            summary.put(InstanceBackupModel.SUMMARY_DATABASES, RestoreWaits.summaryOf(instanceId));
            attempt.borg = new BorgBackups.Capture(Objects.requireNonNull(attempt.repository), begun, instanceId,
                String.valueOf((Object) owner.get(InstanceModel.NAME)), held, binds, files, staging, summary,
                dataBytes, heldAt, taken == null ? null : taken.words(), machineState,
                volumes == null ? Map.of() : volumes.named());
            return begun.backupId();
        } catch (IOException | RuntimeException error) {
            throw captureFailed(attempt, instanceId, null, started, owner, staging, error);
        }
    }

    /**
     * @return what a sparse restore of each image of the machine's hold writes and each image's length, read by a
     *         helper binding only the hold; null when not every image could be read (its restore then counts their
     *         lengths as Borg lists them)
     */
    private static BorgBackups.@Nullable HeldBytes writtenBytes(@NonNull Attempt attempt, int instanceId,
                                                                BorgBackups.@NonNull Begun begun,
                                                                @NonNull Map<String, String> binds,
                                                                @NonNull Guest guest) {
        Map<String, String> held = new LinkedHashMap<>();
        List<BorgBackups.HeldImage> images = new ArrayList<>();
        held.put(guest.hold().guest(), GUEST_BOUND);
        images.add(new BorgBackups.HeldImage(guest.facts().disks().get(0).device(), GUEST_BOUND + "/root.img"));
        for (NativeSnapshotSupport.HeldDisk disk : guest.hold().disks()) {
            if (disk.sizeGb() == null) {
                return null;
            }
            held.put(disk.folder(), binds.get(disk.folder()));
            images.add(new BorgBackups.HeldImage(disk.device(), binds.get(disk.folder()) + "/root.img"));
        }
        return BorgBackups.writtenBytes(Objects.requireNonNull(attempt.repository), instanceId,
            BorgHelper.Launch.measuring(instanceId, begun.label(), held), images, BorgBackups.MACHINE_BLOCK);
    }

    /** @return a declared folder as a manifest carries it */
    static BackupManifest.@NonNull VolumeDeclaration declarationOf(@NonNull Row volume) {
        return new BackupManifest.VolumeDeclaration(volume.get(InstanceVolumeModel.NAME),
            volume.get(InstanceVolumeModel.CONTAINER_PATH), volume.get(InstanceVolumeModel.QUOTA_BYTES),
            Boolean.TRUE.equals(volume.get(InstanceVolumeModel.EXCLUSIVE)),
            Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)),
            Boolean.TRUE.equals(volume.get(InstanceVolumeModel.MANAGED)), InstanceVolumes.carriedAreaOf(volume),
            InsideFolders.of(volume));
    }

    /** @return the owner's folders that are not kept, whose declarations a backup carries and none of their files */
    private static @NonNull List<BackupManifest.VolumeDeclaration> notKeptOf(int instanceId) {
        List<BackupManifest.VolumeDeclaration> notKept = new ArrayList<>();
        for (Row volume : InstanceVolumes.declaredFor(instanceId)) {
            if (!InstanceVolumes.kept(volume)) {
                notKept.add(declarationOf(volume));
            }
        }
        return notKept;
    }

    /**
     * @return the format a backup of the app is written as now, the one a move announces before it starts: an app
     *         owning folders carries them, which only a build reading {@link BackupManifest#VERSION_FOLDERS} reads
     */
    public static int manifestFormatOf(int appId) {
        return !InstanceVolumes.writeOnceFor(appId).isEmpty() ? BackupManifest.VERSION_WRITE_ONCE
            : BackupManifest.writtenAs(!Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId)).isEmpty());
    }

    /**
     * Capture the control-plane facts beside the settings map: the template binding, the
     * crash policy, the groupings, and the table-backed variable and config-file rows.
     *
     * The settings map stays RAW on purpose (see {@link BackupManifest}); this is where
     * the values it does not contain come from. Secret values ride here in plaintext,
     * inside the whole-archive encryption -- the same protection the settings map has
     * always had, and deliberately not a second encryption path.
     *
     * AIDEV-NOTE: only the instance's OWN variable rows are captured, never the
     * environment's. Those are the deploy-time BASELINE of a grouping the restore cannot
     * re-establish (restore-to-new charges the RESTORING actor, so the ProjectGuards
     * owner-match would refuse the grouping); folding them in would convert inherited
     * values into owned ones and quietly change what the record IS.
     *
     * AIDEV-NOTE: a TEMPLATE_ID whose template row is gone captures no binding at all.
     * Recording a dangling id would let the restore re-plant the same dangling pointer,
     * and there is no name to re-bind by. The resource refuses deleting a template still
     * in use, so this is a repair case, not a normal one.
     */
    static @NonNull InstanceProfile profileOf(@NonNull Row row, int instanceId) {
        TemplateRef template = null;
        Integer templateId = row.get(InstanceModel.TEMPLATE_ID);
        if (templateId != null) {
            Row stored = Models.get(InstanceTemplateModel.class).findById(templateId);
            if (stored != null) {
                Integer templateVersion = stored.get(InstanceTemplateModel.VERSION);
                template = new TemplateRef(templateId,
                    String.valueOf((Object) stored.get(InstanceTemplateModel.NAME)),
                    templateVersion != null ? templateVersion : 1);
            }
        }
        String crashPolicy = row.get(InstanceModel.CRASH_POLICY);

        List<VariableEntry> variables = new ArrayList<>();
        for (Row variable : Models.get(InstanceVariableModel.class).findByInstanceId(instanceId)) {
            String key = variable.get(InstanceVariableModel.KEY);
            // A row Hohenheim wrote (an app's sandbox key and address) belongs to this app on this server alone: a copy
            // or a restore that carried it would hand the app's bearer key to another app. A row the app authored is
            // carried whatever its name.
            if (key == null || key.isBlank() || SystemVariables.isMarked(variable)) {
                continue;
            }
            // Fail closed: a kind nobody recognizes is carried as a SECRET, never as plain.
            VariableKind kind = VariableKind.of(variable.get(InstanceVariableModel.KIND));
            String value = kind.isSecret()
                ? variable.get(InstanceVariableModel.SECRET_VALUE)
                : variable.get(InstanceVariableModel.PLAIN_VALUE);
            variables.add(new VariableEntry(key, kind.token(), value == null ? "" : value,
                variable.get(InstanceVariableModel.DELIVERY)));
        }

        List<FileEntry> files = new ArrayList<>();
        for (Row file : Models.get(InstanceFileModel.class).findByInstanceId(instanceId)) {
            String path = file.get(InstanceFileModel.CONTAINER_PATH);
            if (path == null || path.isBlank()) {
                continue;
            }
            String content = file.get(InstanceFileModel.CONTENT);
            String mode = file.get(InstanceFileModel.MODE);
            files.add(new FileEntry(path, content == null ? "" : content,
                mode == null || mode.isBlank() ? "0644" : mode,
                file.get(InstanceFileModel.GENERATED_BY)));
        }

        // An application's runtime image rides its own entry; one authority per fact in the archive.
        Integer runtimeImageId = row.get(InstanceModel.RUNTIME_IMAGE_ID);
        Row runtimeImage = runtimeImageId != null && !InstanceKinds.isReleaseManaged(row.get(InstanceModel.KIND))
            ? Models.get(RuntimeImageModel.class).findById(runtimeImageId) : null;
        Integer imageAppId = row.get(InstanceModel.IMAGE_APP_ID);
        Row imageApp = imageAppId == null ? null : StoredRows.byId(Models.get(InstanceModel.class), imageAppId);
        return new InstanceProfile(template,
            crashPolicy != null ? crashPolicy : InstanceModel.CRASH_NONE,
            environmentName(row.get(InstanceModel.ENVIRONMENT_ID)),
            targetName(row.get(InstanceModel.BACKUP_TARGET_ID)),
            List.copyOf(variables), List.copyOf(files),
            runtimeImage != null ? runtimeIdentity(runtimeImage) : null,
            imageAppId == null ? null
                : imageApp != null ? String.valueOf((Object) imageApp.get(InstanceModel.NAME)) : imageAppId.toString());
    }

    /** The grouping environment's name, or null when unset or dangling. */
    private static @Nullable String environmentName(@Nullable Integer environmentId) {
        Row row = Models.get(EnvironmentModel.class).findById(environmentId);
        return row != null ? row.get(EnvironmentModel.NAME) : null;
    }

    /** The backup destination's name, or null when unset or dangling. */
    private static @Nullable String targetName(@Nullable Integer targetId) {
        return BackupTargetModel.nameOf(targetId);
    }

    // -- restore-side re-materialization ---------------------------------------

    /**
     * The template this controller may bind the restored record to: the manifest's id,
     * but only when the local template with that id carries the SAME name.
     *
     * An archive is portable by design, so on another controller that id names a
     * different catalog entry -- binding by id alone would attach the instance to an
     * unrelated template and hand {@code InstanceImagePolicy} a bogus authority to judge
     * against. A mismatch is reported, never guessed at.
     */
    static @Nullable Integer localTemplateId(
            @Nullable InstanceProfile profile, @NonNull List<String> notRestored) {
        TemplateRef template = profile != null ? profile.template() : null;
        if (template == null) {
            return null;
        }
        Row local = Models.get(InstanceTemplateModel.class).findById(template.id());
        if (local != null && template.name().equals(local.get(InstanceTemplateModel.NAME))) {
            return template.id();
        }
        notRestored.add("template binding to '" + template.name() + "' (#" + template.id()
            + ", version " + template.version() + "): "
            + (local == null ? "no template with that id exists on this controller"
                : "template #" + template.id() + " here is '"
                    + local.get(InstanceTemplateModel.NAME) + "'"));
        return null;
    }

    /** The source's backup destination, re-bound BY NAME (ids do not travel between controllers). */
    static @Nullable Integer localTargetId(
            @Nullable InstanceProfile profile, @NonNull List<String> notRestored) {
        String name = profile != null ? profile.backupTargetName() : null;
        if (name == null) {
            return null;
        }
        Integer local = BackupTargetModel.idNamed(name);
        if (local != null) {
            return local;
        }
        notRestored.add("backup destination '" + name + "': no target with that name exists"
            + " on this controller, so the restored instance backs up nowhere until one"
            + " is chosen");
        return null;
    }

    /**
     * Report the project grouping as unrestorable.
     *
     * AIDEV-NOTE: this is a STRUCTURAL limit, not an omission. The environment guard
     * (ProjectGuards) refuses a grouping whose project does not own the record, and
     * restore-to-new charges the RESTORING operator rather than the source's owner (the
     * operator-only refusal above says so). Re-binding the environment would therefore
     * either be refused by the guard or require the restore to adopt the source's
     * ownership -- a different decision than this method is allowed to make. So it is
     * NAMED instead of silently dropped, and an operator re-groups deliberately.
     */
    static void noteUnrestorableGrouping(
            @Nullable InstanceProfile profile, @NonNull List<String> notRestored) {
        String environment = profile != null ? profile.environmentName() : null;
        if (environment != null) {
            notRestored.add("environment grouping '" + environment + "': a restore is"
                + " charged to the restoring operator, so the project that owns that"
                + " environment does not own this record; re-group it by hand");
        }
    }

    /**
     * Re-create the instance's own variable rows through the ordinary write funnel, so
     * secrets land in the encrypted carrier and a live console starts redacting them.
     */
    static void restoreVariables(int instanceId,
                                         @Nullable InstanceProfile profile) {
        if (profile == null) {
            return;
        }
        InstanceVariables variables = new InstanceVariables();
        for (VariableEntry variable : profile.variables()) {
            // A restored value reaches the app as it did (a file-delivered key stays out of its environment); a token
            // this Hohenheim does not know is kept, never put in the environment (VariableDelivery.of).
            variables.storeValue(instanceId, null, variable.key(), variable.kind(),
                variable.value(), variable.delivery() == null ? VariableDelivery.ENVIRONMENT
                    : VariableDelivery.of(variable.delivery()));
        }
    }

    /**
     * Re-create the instance's config-file rows (the {@code copyFiles} shape a template
     * create uses). GENERATED rows are deliberately NOT re-created: they belong to a
     * DECLARING record this restore is not a copy of, their attribution may only be
     * written inside the GeneratedRows system scope, and a hand-authored row on a
     * generated path is exactly what the owning tier refuses next time it materializes.
     */
    static void restoreFiles(int instanceId,
                                     @Nullable InstanceProfile profile,
                                     @NonNull List<String> notRestored) {
        if (profile == null) {
            return;
        }
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        for (FileEntry file : profile.files()) {
            if (file.generatedBy() != null) {
                notRestored.add("config file " + file.containerPath() + ": generated by "
                    + file.generatedBy() + ", so it belongs to that record and is"
                    + " re-materialized by it, never copied");
                continue;
            }
            Row row = files.createEmptyRow();
            row.set(InstanceFileModel.INSTANCE_ID, instanceId);
            row.set(InstanceFileModel.CONTAINER_PATH, file.containerPath());
            row.set(InstanceFileModel.CONTENT, file.content());
            row.set(InstanceFileModel.MODE, file.mode());
            // A restored record of Hohenheim's copy, never an owner's set: the restored volume keeps its own file.
            OwnedFileParts.byHohenheim(() -> files.save(row));
        }
    }

    /**
     * Count what the DATABASE holds against what the manifest declared, before any
     * payload moves.
     *
     * AIDEV-NOTE: this counts stored rows rather than trusting the loop above, because
     * the defect it guards is precisely "a step did less than it claimed and reported
     * success" -- {@code InstanceService.stageConfigFiles} returns early on an empty
     * file list, so a restore that materialized nothing would deploy a workload with no
     * configuration and no refusal anywhere. A version-1 manifest declares nothing and
     * is therefore never accused of losing anything.
     *
     * @throws IOException naming the shortfall; the caller stamps the record ERROR
     */
    static void requireRematerialized(@Nullable InstanceProfile profile,
                                              int instanceId) throws IOException {
        if (profile == null) {
            return;
        }
        int declaredFiles = 0;
        for (FileEntry file : profile.files()) {
            if (file.generatedBy() == null) {
                declaredFiles++;
            }
        }
        int storedFiles = Models.get(InstanceFileModel.class).findByInstanceId(instanceId).size();
        if (storedFiles != declaredFiles) {
            throw new IOException("The backup declares " + declaredFiles + " restorable"
                + " config file(s) but the restored instance holds " + storedFiles
                + "; refusing to deploy a workload without the configuration its backup"
                + " carried");
        }
        int declaredVariables = profile.variables().size();
        int storedVariables = Models.get(InstanceVariableModel.class)
            .findByInstanceId(instanceId).size();
        if (storedVariables != declaredVariables) {
            throw new IOException("The backup declares " + declaredVariables + " variable(s)"
                + " but the restored instance holds " + storedVariables
                + "; refusing to deploy a workload without the values its backup carried");
        }
    }


    /**
     * Record the restore on the NEW instance, naming its losses.
     *
     * AIDEV-NOTE: explicit, in the authority rather than the CMS row action, for the
     * reason {@code InstanceSnapshots.recordRestore} documents -- and because the losses
     * must outlive the toast that showed them once. The activity row is where an
     * operator finds out, a week later, why the restored instance has no template.
     */
    private static void recordRestore(int instanceId, @Nullable Object backupId,
                                      @NonNull Restored restored) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (backupId != null) {
            body.put(HohenheimActivityAction.BACKUP_KEY, backupId);
        }
        if (!restored.complete()) {
            body.put(HohenheimActivityAction.LOSSES_KEY, restored.describeLosses());
        }
        if (!restored.movedPorts().isEmpty()) {
            body.put(HohenheimActivityAction.MOVED_PORTS_KEY, List.copyOf(restored.movedPorts()));
        }
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(HohenheimActivityAction.RESTORED_BACKUP, body));
    }

    /**
     * Create a copy's NEW record, of a backup or of a running app: the columns beside its name, kind, settings and
     * host set before the save, the backup target re-bound by name, what it cannot carry named in
     * {@code notRestored}.
     *
     * AIDEV-NOTE: the columns BESIDE name/kind/settings/host are set here, before the save, not stamped afterwards:
     * crash policy and template binding are ordinary create-time facts, and a record that exists for even one write
     * without them is a record whose hooks judged the wrong instance. No game address, deliberately: the same name on
     * this copy would take the players from the original (GameAddresses); the operator points it here on the copy's
     * Configuration when that is what they want.
     *
     * @param templateId the template the record binds to, already judged ({@link #localTemplateId})
     * @param environmentId the grouping a tenant's restore lands in, null for an operator's
     * @param sourceId the record the copy is made of, null when that is unknown here (a move)
     * @return the record, unsaved: the caller saves it, a move adopting its code in the insert's own transaction
     */
    static @NonNull Row copyRecord(@NonNull String name, @NonNull String kind, @NonNull CopyIdentity identity,
                                       int serverId, @Nullable Integer runtimeImageId, @Nullable Integer templateId,
                                       @Nullable InstanceProfile profile, @Nullable Integer environmentId,
                                       @Nullable Integer sourceId, @NonNull List<String> notRestored) {
        Row record = Models.get(InstanceModel.class).createEmptyRow();
        record.set(InstanceModel.NAME, name);
        record.set(InstanceModel.KIND, kind);
        record.set(InstanceModel.SETTINGS, identity.settings());
        record.set(InstanceModel.HOST_ID, serverId);
        record.set(InstanceModel.RUNTIME_IMAGE_ID, runtimeImageId);
        record.set(InstanceModel.CRASH_POLICY, profile != null ? profile.crashPolicy() : InstanceModel.CRASH_NONE);
        record.set(InstanceModel.TEMPLATE_ID, templateId);
        record.set(InstanceModel.BACKUP_TARGET_ID, localTargetId(profile, notRestored));
        noteUnrestorableGrouping(profile, notRestored);
        noteSchedulesStay(sourceId, notRestored);
        identity.noteMac(notRestored);
        if (environmentId != null) {
            record.set(InstanceModel.ENVIRONMENT_ID, environmentId);
        }
        return record;
    }

    /**
     * Names the schedules of the app a copy is made of: they stay with it, and the copy starts with none, as a backup
     * carries none.
     */
    static void noteSchedulesStay(@Nullable Integer sourceId, @NonNull List<String> notRestored) {
        int schedules = sourceId == null ? 0
            : Models.get(RecordScheduleModel.class).findForRecord(InstanceModel.MODEL_ID, sourceId).size();
        if (schedules > 0) {
            notRestored.add(schedules + " schedule(s) of the app it was made of: they stay with that app, and this"
                + " one starts with none of its own");
        }
    }

    /**
     * A FAILED row for an attempt that stored nothing, written once the instance's claim is let go; none for an
     * attempt that keeps no failed row.
     */
    private void failedRow(@NonNull Attempt attempt, int instanceId, @Nullable Integer targetId,
                           @NonNull Instant started, @Nullable String key, @NonNull String error) {
        if (attempt.begun != null) {
            // Its row exists since before the capture: failed there, its copies removed by its journal.
            release(attempt.held);
            BorgBackups.captureFailed(attempt.begun.backupId(), attempt.keepsFailed,
                Objects.requireNonNullElse(StoredRefusalWords.read(error), Microcopy.literal(error)));
            return;
        }
        if (!attempt.keepsFailed) {
            return;
        }
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        backup.set(InstanceBackupModel.INSTANCE_ID, instanceId);
        backup.set(InstanceBackupModel.TARGET_ID, targetId);
        backup.set(InstanceBackupModel.STARTED_AT, started);
        backup.set(InstanceBackupModel.FINISHED_AT, Now.instant());
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
        backup.set(InstanceBackupModel.REMOTE_KEY, key);
        backup.set(InstanceBackupModel.ERROR, error);
        this.instances.operations().afterRelease(instanceId, () -> Models.get(InstanceBackupModel.class).save(backup));
    }

    /**
     * Holds an owner's declared host volumes at their snapshot's instant before a lane whose own capture keeps the app
     * running (the native export's): held still the way its kind says, stopped for the instant and started again or
     * its game package's pause, and let go before the capture.
     *
     * @param taken gets how the app was held still; left null when it declares no host volume
     * @return the held snapshots, empty when it declares none
     * @throws Violations naming the backup's failure, its row written, when the stop, the snapshot or the start failed
     */
    private InstanceVolumes.@NonNull Held heldAtInstant(@NonNull Attempt attempt, int instanceId, @NonNull Row owner,
                                                        @NonNull Resolved resolved, boolean wasRunning,
                                                        @NonNull String serverName,
                                                        SnapshotInstant.@Nullable Taken @NonNull [] taken,
                                                        @Nullable Integer targetId, @NonNull Instant started) {
        if (!InstanceVolumes.keepsAny(instanceId)) {
            return holdFolders(attempt, instanceId, serverName);
        }
        int runtimeId = resolved.row().get(InstanceModel.ID);
        SnapshotPause pause = SnapshotInstant.pauseFor(resolved.handler(), owner, wasRunning, false, true);
        Instant stoppedAt = pause == SnapshotPause.STOPPED ? Now.instant() : null;
        InstanceVolumes.Held held = null;
        Exception failure = null;
        try {
            if (stoppedAt != null) {
                // Marked before the stop: a restart of Hohenheim that cuts the capture off starts it again.
                InstanceService.owesCaptureStart(runtimeId, true);
                TenantWrites.inAuthorizedOperation(() -> this.instances.stop(runtimeId));
            }
            held = SnapshotInstant.take(owner, pause, () -> holdFolders(attempt, instanceId, serverName));
        } catch (IOException | RuntimeException error) {
            failure = error;
        }
        if (stoppedAt != null) {
            try {
                // The container it was stopped in, as the volume lane's capture starts it (startCaptured).
                TenantWrites.inAuthorizedOperation(() -> this.instances.startCaptured(runtimeId));
            } catch (RuntimeException restartFailed) {
                release(held);
                if (failure != null) {
                    restartFailed.addSuppressed(failure);
                }
                Microcopy notRestarted = notRestarted(restartFailed);
                failedRow(attempt, instanceId, targetId, started, null, stored(notRestarted));
                Violations refused = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                    "instance_backup_failed", owner, null).withArg("reason", notRestarted));
                refused.initCause(restartFailed);
                throw refused;
            } finally {
                InstanceService.owesCaptureStart(runtimeId, false);
            }
        }
        if (failure != null) {
            failedRow(attempt, instanceId, targetId, started, null, stored(captureWords(owner, failure)));
            Violations refused = Violations.ofForm(HohenheimViolations.instanceRefusalText(
                "instance_backup_failed", owner, null).withArg("reason", captureWords(owner, failure)));
            refused.initCause(failure);
            throw refused;
        }
        taken[0] = SnapshotInstant.Taken.of(owner, pause, false, stoppedAt == null ? null
            : Duration.between(stoppedAt, Now.instant()));
        return held;
    }

    /** Lets held snapshots go, when there are any. */
    private static void release(InstanceVolumes.@Nullable Held held) {
        if (held != null) {
            held.close();
        }
    }

    /** Lets an app's held folders go, when there are any. */
    private static void release(SharedFolders.@Nullable HeldFolders held) {
        if (held != null) {
            held.close();
        }
    }

    /**
     * Why a backup failed when the app its capture stopped did not start again, the reason the deploy vocabulary's
     * (DeployFailure), never the failure's own text.
     *
     * @return the words, unresolved, each reader reads in their own language
     */
    static @NonNull Microcopy notRestarted(@NonNull Throwable restartFailed) {
        return HohenheimMicrocopy.VIOLATIONS.of("instance_backup_not_restarted")
            .withArg("reason", DeployFailure.reasonOf(restartFailed));
    }

    /** @return words as a backup row's error keeps them ({@link StoredRefusalWords}), told in each reader's words */
    public static @NonNull String stored(@NonNull Microcopy words) {
        return Objects.requireNonNull(StoredRefusalWords.line(words), "a backup's words store as words");
    }

    /**
     * How many copies of a captured volume the drive of a work folder holds at once when the archive is built on that
     * drive too (a storage in a folder on it): the volume's tar, and the archive it is written into encrypted as it
     * goes (BackupArchive.create keeps no plain zip). A folder read straight into its archive is one copy there. An
     * archive a storage elsewhere takes as it is written, or one in place on another drive, leaves only the tars.
     */
    private static final int STAGED_COPIES = 2;

    /**
     * What a backup will write, counted before anything stops.
     *
     * @param staged   what is captured into files on the staging disk first: a container's named volumes, a
     *                 machine's export, its disks and its declared folders
     * @param streamed the folders read from their snapshots straight into the archive, which no file holds first
     */
    public record Counted(long staged, long streamed) {

        /** @return all of it, what its storage keeps */
        public long total() {
            return Math.addExact(this.staged, this.streamed);
        }
    }

    /**
     * The most one capture of a backup may write in its work folder: the room its drive has, the reserve kept free
     * there aside, shared by the copies the archive is built through.
     *
     * AIDEV-NOTE: a capture streams to the work folder's drive (nothing of it sits in the heap), so it is that drive's
     * room which bounds a backup, never {@code backup_max_archive_mb}, the ceiling of a snapshot's and a move's
     * archives: a game world many times that size backs up wherever its work folder can hold it (found 2026-11-29 on
     * Daystrom, a 4.6 GB world refused by the 1 GB ceiling with no cause named). An archive written in place on that
     * same drive (a storage on the area the work folder is on) is built there beside the captures, so it counts too.
     *
     * @param work          the work folder ({@link #workRoot})
     * @param inPlace       the folder the archive is written in place in, null when it is staged or sent elsewhere
     * @param counted       what the capture will write, counted before it ({@link #measuredData}); null when uncounted
     * @param archiveStaged whether the archive counts on the work folder's drive wherever it is written (a move)
     * @throws Violations {@code instance_backup_no_room} or {@code instance_backup_no_room_for_data} before anything
     *                    stops
     */
    private static long captureCap(@NonNull Row owner, @NonNull Path work, @Nullable Path inPlace,
                                   @Nullable Counted counted, boolean archiveStaged) {
        try {
            Files.createDirectories(work);
            return captureCap(owner, work, freeOn(work), counted, archiveStaged || liesBeside(work, inPlace));
        } catch (IOException unreadable) {
            throw HohenheimViolations.instanceRefusal("instance_backup_failed", owner, unreadable);
        }
    }

    /** @return whether an archive written in place in {@code inPlace} fills the drive the work folder is on */
    private static boolean liesBeside(@NonNull Path work, @Nullable Path inPlace) {
        try {
            return inPlace != null && Files.isDirectory(inPlace)
                && Files.getFileStore(work).equals(Files.getFileStore(inPlace));
        } catch (IOException unreadable) {
            // Not known to be another drive: the larger room is asked.
            return true;
        }
    }

    /** @return what the disk holding {@code folder} has free for this process */
    private static long freeOn(@NonNull Path folder) throws IOException {
        return Files.getFileStore(folder).getUsableSpace();
    }

    /** @return what the disk holding {@code folder} has free, null when it could not be read */
    private static @Nullable Long freeOrNull(@NonNull Path folder) {
        try {
            return freeOn(folder);
        } catch (IOException unread) {
            return null;
        }
    }

    /** @return the work folder of a backup to, or a restore from, a storage by id (AreaStorages.workRootOf) */
    private static @NonNull Path workRoot(@Nullable Integer storageId) {
        Row storage = storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
        return AreaStorages.workRootOf(storage);
    }

    /** @return the work folder of a restore of a backup read from {@code target}: staging_path for a Borg one's */
    private static @NonNull Path restoreWork(@NonNull Row backup, @Nullable StorageAdapter target) {
        return target == null ? stagingRoot() : workRoot(backup.get(InstanceBackupModel.TARGET_ID));
    }

    /**
     * The DECISION half of {@link #captureCap(Row, Path, Path, Counted, boolean)}, reachable without a disk.
     *
     * @param freeBytes     what the staging disk has free
     * @param counted       what the capture will write as counted before it, null when the daemon could not count it
     *                      (the capture's own bound then judges it as it goes)
     * @param archiveStaged whether the archive is built on the staging disk too
     * @throws Violations {@code instance_backup_no_room} (no reserve) or {@code instance_backup_no_room_for_data}
     *                    (not the whole backup), naming the folder, what is free and what the backup needs
     */
    public static long captureCap(@NonNull Row owner, @NonNull Path staging, long freeBytes, @Nullable Counted counted,
                                  boolean archiveStaged) {
        long reserve = DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
        long cap = (freeBytes - reserve) / (archiveStaged ? STAGED_COPIES : 1);
        String name = String.valueOf((Object) owner.get(InstanceModel.NAME));
        String folder = staging.toAbsolutePath().toString();
        if (cap <= 0) {
            throw noRoom(HohenheimMicrocopy.VIOLATIONS.of("instance_backup_no_room")
                .withArg("name", name).withArg("free", freeBytes).withArg("needed", reserve)
                .withArg("folder", folder), staging);
        }
        long needed = counted == null ? 0 : stagingRoom(counted, archiveStaged);
        if (counted != null && needed > freeBytes) {
            throw noRoom(HohenheimMicrocopy.VIOLATIONS.of("instance_backup_no_room_for_data")
                .withArg("name", name).withArg("data", counted.total()).withArg("needed", needed)
                .withArg("short", needed - freeBytes)
                .withArg("reserve", reserve).withArg("free", freeBytes).withArg("folder", folder), staging);
        }
        return cap;
    }

    /**
     * @return the staging room a backup needs at its fullest: what it captures into files there, the archive built
     *         there beside them when {@code archiveStaged} (the files and the folders it reads straight in), and the
     *         reserve
     */
    public static long stagingRoom(@NonNull Counted counted, boolean archiveStaged) {
        long held = archiveStaged
            ? Math.addExact(Math.multiplyExact(STAGED_COPIES, counted.staged()), counted.streamed())
            : counted.staged();
        return Math.addExact(held, DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
    }

    /**
     * @return the folder of this machine a backup to the storage writes its archive in place in: a folder storage
     *         (AreaStorages.folderOf), null for any other storage or none
     */
    private static @Nullable Path inPlaceFolder(@Nullable Integer targetId) {
        Row storage = targetId == null ? null : Models.get(BackupTargetModel.class).findById(targetId);
        return storage == null ? null : AreaStorages.folderOf(storage);
    }

    /**
     * Refuses a backup its storage has no room for, before anything stops: what it captures and
     * {@link DatabaseBackups#DUMP_FREE_RESERVE_BYTES} must be free there, as a dump's storage keeps. A storage that
     * cannot tell its room (an S3 store), or whose read of it failed right after its check passed, is judged by
     * nothing here: its own refusal of the put is the answer then, never a room taken for none.
     *
     * @return what the storage has free past the reserve, {@link Long#MAX_VALUE} when it cannot tell
     * @throws Violations as {@link #judgeTargetRoom} refuses
     */
    private static long requireTargetRoom(@NonNull Row owner, @Nullable Integer targetId,
                                          @NonNull StorageAdapter target, @Nullable Long dataBytes) {
        Optional<Long> free;
        try {
            free = BackupStorages.freeBytes(target);
        } catch (IOException unread) {
            Blast.log("BACKUP: the room of storage", BackupTargetModel.nameOf(targetId), "could not be read:",
                unread.getMessage());
            return Long.MAX_VALUE;
        }
        if (free.isEmpty()) {
            return Long.MAX_VALUE;
        }
        judgeTargetRoom(owner, Objects.requireNonNullElse(BackupTargetModel.nameOf(targetId), ""), free.get(),
            dataBytes);
        return free.get() - DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
    }

    /**
     * The DECISION half of {@link #requireTargetRoom}, reachable without a storage to measure.
     *
     * @param dataBytes what the capture writes as counted before it, null when uncounted (the reserve alone is judged)
     * @throws Violations {@code instance_backup_no_target_room} naming the storage, what is free and what is needed
     */
    public static void judgeTargetRoom(@NonNull Row owner, @NonNull String storage, long freeBytes,
                                       @Nullable Long dataBytes) {
        long reserve = DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
        long needed = Math.addExact(dataBytes == null ? 0 : dataBytes, reserve);
        if (freeBytes < needed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_backup_no_target_room")
                .withArg("name", String.valueOf((Object) owner.get(InstanceModel.NAME))).withArg("storage", storage)
                .withArg("free", freeBytes).withArg("needed", needed).withArg("reserve", reserve)
                .withArg("short", needed - freeBytes));
        }
    }

    /**
     * A refusal for room on a staging disk, ending in what this server keeps on that disk ({@link #keptBeside}), in
     * words true on a screen and to a tool's caller alike: each kept one deleted by its code (R10 Q2).
     */
    private static @NonNull Violations noRoom(@NonNull Microcopy words, @NonNull Path staging) {
        return Violations.ofForm(words.withArg("kept", keptBeside(staging)));
    }

    /**
     * What this server keeps on the disk of a staging folder, as a refusal for room says it: the backups and dumps
     * stored in a folder of this server on that disk, largest first, each by its code and size where the work in
     * flight may read it (every one, never "and 4 more": R10 Q2), the ones it may not read summed, with the way to
     * delete them.
     *
     * AIDEV-NOTE: only what the records know (a storage's folder, a row's stored size), never a scan of the disk: what
     * else fills it (another program's files, an app's volumes) is not Hohenheim's to name.
     */
    static @NonNull Microcopy keptBeside(@NonNull Path staging) {
        FileStore disk = DiskSpace.storeOf(staging);
        List<Integer> folders = new ArrayList<>();
        if (disk != null) {
            for (Row target : Models.get(BackupTargetModel.class).find().all()) {
                Identifier kind = HohenheimStorages.kindOf(target);
                Path folder = StorageKinds.localFolder(kind, StorageKindRegistry.settingsOf(kind,
                    RawValues.map(target.get(BackupTargetModel.SETTINGS))));
                if (folder != null && disk.equals(DiskSpace.storeOf(folder))) {
                    folders.add(target.get(BackupTargetModel.ID));
                }
            }
        }
        List<Kept> kept = new ArrayList<>();
        if (!folders.isEmpty()) {
            for (Row backup : Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.TARGET_ID.in(folders)).all()) {
                Long size = backup.get(InstanceBackupModel.SIZE_BYTES);
                Integer instance = backup.get(InstanceBackupModel.INSTANCE_ID);
                if (size != null && size > 0) {
                    kept.add(new Kept(InstanceBackupModel.MODEL_ID, backup.get(InstanceBackupModel.ID),
                        InstanceModel.MODEL_ID, instance, size));
                }
            }
            for (Row dump : Models.get(DatabaseDumpModel.class).find()
                    .where(DatabaseDumpModel.TARGET_ID.in(folders)).all()) {
                Long size = dump.get(DatabaseDumpModel.SIZE_BYTES);
                if (size != null && size > 0) {
                    kept.add(new Kept(DatabaseDumpModel.MODEL_ID, dump.get(DatabaseDumpModel.ID),
                        DatabaseModel.MODEL_ID, dump.get(DatabaseDumpModel.DATABASE_ID), size));
                }
            }
        }
        if (kept.isEmpty()) {
            return HohenheimMicrocopy.VIOLATIONS.of("staging_kept_nothing");
        }
        kept.sort(Comparator.comparingLong(Kept::bytes).reversed());
        List<Microcopy> named = new ArrayList<>();
        int others = 0;
        long othersBytes = 0;
        for (Kept one : kept) {
            String code = ReadableRecords.readable(one.readModel(), one.readId())
                ? RecordCodes.codeUnjudged(one.model(), String.valueOf(one.id())) : null;
            if (code == null) {
                others++;
                othersBytes += one.bytes();
            } else {
                named.add(item(code, one));
            }
        }
        if (others > 0) {
            named.add(HohenheimMicrocopy.VIOLATIONS.of("staging_kept_others").withArg("count", others)
                .withArg("size", othersBytes));
        }
        return HohenheimMicrocopy.VIOLATIONS.of("staging_kept").withArg("kept", List.copyOf(named));
    }

    /** @return one kept backup or dump as a refusal for room names it: its code and size */
    private static @NonNull Microcopy item(@NonNull String code, @NonNull Kept one) {
        return HohenheimMicrocopy.VIOLATIONS.of("staging_kept_item").withArg("code", code).withArg("size", one.bytes());
    }

    /**
     * One backup or dump kept in a folder of this server.
     *
     * @param readModel the record whose reading lets a refusal name it: the app a backup is of, the database of a dump
     */
    private record Kept(@NonNull Identifier model, int id, @NonNull Identifier readModel, @Nullable Integer readId,
                        long bytes) {
    }

    /**
     * The staging room a restore reading a pinned archive needs at its fullest (pinVerified): the encrypted copy for
     * its whole span (none for a stored file of this server, read where it lies), beside the larger of the files it
     * takes whole (daemon volumes' tars, a machine's export and disks) and the fresh backup an in-place restore takes
     * of the data first ({@link #stagingRoom}), which empties staging before those files are written; the reserve
     * beside them. A restore to a new app takes no fresh backup: its data is nothing.
     *
     * @param beside whether the fresh backup's archive is written on that drive too
     */
    public static long pinnedRestoreRoom(long copyBytes, long fileBytes, @NonNull Counted fresh, boolean beside) {
        return Math.addExact(copyBytes, Math.max(Math.addExact(fileBytes, DatabaseBackups.DUMP_FREE_RESERVE_BYTES),
            stagingRoom(fresh, beside)));
    }

    /**
     * Refuses a restore whose staging cannot hold what it writes there ({@link #pinnedRestoreRoom}), before anything
     * stops; a backup whose size is not on its row, files or data not known, leave it to the writes' own failure
     * (BackupArchive.NotWritten).
     *
     * @param instance the app restored in place, null for a restore to a new app
     * @param work     the restore's work folder ({@link #restoreWork}), the drive whose room is judged
     * @param files    the bytes it takes whole as files, null when not known
     * @param data     what the app holds now, as its fresh backup writes it; null when not known
     * @param read     whether the archive was read already: its copy then lies in staging, counted as free before it
     * @throws Violations {@code backup_restore_pinned_no_room} naming the folder, the sizes and what is free
     */
    private void requirePinnedRoom(@Nullable Row instance, @NonNull Row backup, @NonNull StorageAdapter target,
                                   @NonNull Path work,
                                   @Nullable Long files, @Nullable Counted data, boolean read) {
        Long archive = backup.get(InstanceBackupModel.SIZE_BYTES);
        if (archive == null || files == null || data == null) {
            return;
        }
        long copy;
        try {
            copy = BackupStorages.localFile(target, backup.get(InstanceBackupModel.REMOTE_KEY)).isPresent() ? 0
                : archive;
        } catch (IOException unread) {
            // The read's own failure names it, before anything changed.
            return;
        }
        Path root = work;
        long free;
        try {
            Files.createDirectories(root);
            free = Math.addExact(freeOn(root), read ? copy : 0);
        } catch (IOException unreadable) {
            // Its room unknown: the read's own failure says so, before anything changed (BackupArchive.NotWritten).
            return;
        }
        // The fresh backup goes where the app's backups go now, which may be another storage than this one's.
        Target now = instance == null ? null : targetOf(instance);
        long needed = pinnedRestoreRoom(copy, files, data, now != null && liesBeside(root, inPlaceFolder(now.id())));
        if (needed > free) {
            throw this.prerequisite.apply(noRoom(HohenheimMicrocopy.VIOLATIONS.of("backup_restore_pinned_no_room")
                .withArg("subject", instance == null ? HohenheimMicrocopy.VIOLATIONS.of("backup_restore_pinned_new")
                    .withArg("backup", InstanceBackupModel.title(backup))
                    : HohenheimMicrocopy.VIOLATIONS.of("backup_restore_pinned_in_place")
                    .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME)))
                    .withArg("backup", InstanceBackupModel.title(backup)).withArg("data", data.total()))
                .withArg("copy", copy == 0 ? Microcopy.literal("")
                    : HohenheimMicrocopy.VIOLATIONS.of("backup_restore_pinned_copy").withArg("archive", copy))
                .withArg("files", files == 0 ? Microcopy.literal("")
                    : HohenheimMicrocopy.VIOLATIONS.of("backup_restore_pinned_files").withArg("files", files))
                .withArg("needed", needed).withArg("short", needed - free)
                .withArg("reserve", DatabaseBackups.DUMP_FREE_RESERVE_BYTES).withArg("free", free)
                .withArg("folder", root.toAbsolutePath().toString()), root));
        }
    }

    /** @return an app an export writes, in words: its name and its code */
    public static @NonNull Microcopy exportSubject(@NonNull Row app) {
        return HohenheimMicrocopy.INSTANCE.of("export_subject_app").withArg("name", InstanceModel.nameOf(app))
            .withArg("code", RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(
                InstanceModel.ID))));
    }

    /**
     * What a capture of the instance will write, counted while it still runs: its volumes (a whole machine's export
     * and its data disks, as its daemon measures them), its host volumes (an application's kept folders among them),
     * and the folders it owns; a machine's host volumes are captured into files beside its export, every other's
     * read straight into the archive as its owned folders are.
     *
     * @param machine the native lane of a whole machine, null for the volume lane ({@code support})
     * @param folders the folders the app owns, each counted as its storage counts it
     * @return null when the daemon or the host could not count it (said in the log), so the capture's own bound
     *         judges it as it goes
     */
    private static @Nullable Counted measuredData(int instanceId, @NonNull Resolved resolved,
                                               @Nullable VolumeSnapshotSupport support,
                                               @Nullable NativeSnapshotSupport machine,
                                               @NonNull Map<String, String> volumes, @NonNull List<Row> folders) {
        if (support == null && machine == null) {
            return null;
        }
        try {
            Long data = machine != null ? machine.exportBytes(resolved.spec())
                : support.volumeBytes(resolved.spec(), volumes);
            Long host = InstanceVolumes.usedBytesAll(instanceId, HostModel.nameOf(resolved.serverId()));
            long owned = 0;
            for (Row folder : folders) {
                Long used = SharedFolders.usedBytes(folder);
                if (used == null) {
                    return null;
                }
                owned += used;
            }
            if (data == null || host == null) {
                return null;
            }
            return machine != null ? new Counted(data + host, owned) : new Counted(data, host + owned);
        } catch (IOException | RuntimeException uncounted) {
            Blast.log("BACKUP: could not count the data of instance", instanceId, "before its capture");
            return null;
        }
    }

    /**
     * Why a capture failed, in words an assistant can act on: the staging disk's room it outgrew, a full disk, a copy
     * that does not hold what was copied ({@link Tar.CopyDiffers}), else the file lanes' own cause ({@link FileFailure}).
     * A capture of a move staging in staging_path.
     */
    static @NonNull Microcopy captureWords(@NonNull Row owner, @NonNull Throwable failure) {
        return captureWords(owner, failure, stagingRoot());
    }

    /** {@link #captureWords(Row, Throwable)} of a capture working in {@code work}. */
    static @NonNull Microcopy captureWords(@NonNull Row owner, @NonNull Throwable failure, @NonNull Path work) {
        if (failure instanceof Violations refused && !refused.isEmpty()) {
            return refused.all().getFirst().message();
        }
        if (AsyncFailures.first(failure, Http11.BodyCapExceededException.class) != null) {
            return pastRoom(owner, work);
        }
        Tar.CopyDiffers differs = AsyncFailures.first(failure, Tar.CopyDiffers.class);
        if (differs != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("copy_differs").withArg("how", differs.difference().words());
        }
        return FileFailure.of(failure).words();
    }

    /** @return the words of a capture larger than its work folder's drive can hold while its backup is built */
    private static @NonNull Microcopy pastRoom(@NonNull Row owner, @NonNull Path work) {
        Path root = work.toAbsolutePath();
        long free;
        try {
            free = freeOn(root);
        } catch (IOException unreadable) {
            free = 0;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("instance_backup_past_room")
            .withArg("name", String.valueOf((Object) owner.get(InstanceModel.NAME)))
            .withArg("free", free).withArg("folder", root.toString());
    }

    /**
     * Refuses a backup whose captures together outgrew their share of the work folder's drive: each capture alone is
     * bounded by {@link #captureCap(Row, Path, Path, Counted, boolean)}, which several volumes may each reach, so their
     * sum is judged before the encrypted archive is built beside them.
     *
     * @throws Violations {@code instance_backup_failed} in the {@code instance_backup_past_room} words
     */
    private static void requireWithinCap(@NonNull Row owner, @NonNull Path work, long cap,
                                         @NonNull List<VolumeSnapshotSupport.CapturedVolume> captured,
                                         @NonNull List<NativeSnapshotSupport.ExportedDisk> disks,
                                         @NonNull List<InstanceVolumes.Archived> hostVolumes,
                                         @NonNull List<SharedFolders.ArchivedFolder> folders) {
        long bytes = 0;
        for (VolumeSnapshotSupport.CapturedVolume volume : captured) bytes += volume.size();
        for (NativeSnapshotSupport.ExportedDisk disk : disks) bytes += disk.size();
        for (InstanceVolumes.Archived volume : hostVolumes) bytes += volume.size();
        for (SharedFolders.ArchivedFolder folder : folders) bytes += folder.size();
        if (bytes > cap) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_backup_failed", owner, null)
                .withArg("reason", pastRoom(owner, work)));
        }
    }

    private static @NonNull EncryptionKeyring keyring() {
        return FieldEncryption.requireKeyring();
    }

    /** @return the configured backup staging root, which migrations stage through too */
    public static @NonNull Path stagingRoot() {
        return Path.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.STAGING_PATH));
    }

    /**
     * The snapshot step of a backup run as it starts (board FO144 5a): for a guest held whole (its kind keeps a disk of
     * its own), the whole system container or virtual machine, as its kind's root says; else counting the folders a
     * backup reads: the app's kept folders ({@link InstanceVolumes#keptFor}) and the shared folders it owns.
     *
     * @return null for an app with no folder (its disks or its image alone), which keeps the declared words
     */
    public static @Nullable Microcopy snapshotStepOf(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        if (kind != null && kind.keepsOwnDisk()) {
            return HohenheimMicrocopy.INSTANCE.of(kind.rootIsPoolFolder() ? "back_up_step_snapshot_container"
                : "back_up_step_snapshot_machine");
        }
        int instanceId = app.get(InstanceModel.ID);
        int folders = InstanceVolumes.keptFor(instanceId).size()
            + Models.get(SharedFolderModel.class).findOwnedBy(List.of(instanceId)).size();
        return folders == 0 ? null
            : HohenheimMicrocopy.INSTANCE.of("back_up_step_snapshot_of").withArg("count", folders);
    }

    /**
     * @return the send step of a backup run as it starts, naming the storage it goes to, and the app's stop around it
     *         where it sends Docker volumes to a Borg repository; null when none resolves
     */
    public static @Nullable Microcopy sendStepOf(@NonNull Row app) {
        Target target = targetOf(app);
        if (target == null) {
            return null;
        }
        return volumesSentStopped(app).isEmpty()
            ? HohenheimMicrocopy.INSTANCE.of("back_up_step_send_to").withArg("storage", target.name())
            : HohenheimMicrocopy.INSTANCE.of("back_up_step_send_stopped").withArg("storage", target.name())
                .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME)));
    }

    /**
     * @return what a person reads before backing the app up: that it stands stopped while its Docker volumes are sent
     *         to its Borg repository, and that moving them to kept folders backs it up without a stop; null for an app
     *         that sends none that way
     */
    public static @Nullable Microcopy stopWordsOf(@NonNull Row app) {
        List<String> volumes = volumesSentStopped(app);
        return volumes.isEmpty() ? null : HohenheimMicrocopy.INSTANCE_BACKUP.of("borg_volumes_stop")
            .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("count", volumes.size())
            .withArg("volumes", String.join(", ", volumes));
    }

    /**
     * @return where the app mounts the Docker volumes a backup of the app to its Borg repository sends while the app
     *         stands stopped, as its capture would find them; empty for none, another storage, or a definition its
     *         daemon could not read (then nothing is said, never a stop that may not come)
     */
    static @NonNull List<String> volumesSentStopped(@NonNull Row app) {
        if (borgStorageOf(app) == null || InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            return List.of();
        }
        try {
            Resolved resolved = new InstanceService().resolve(app.get(InstanceModel.ID));
            return List.copyOf(captureVolumes(resolved, false, resolved.runtime() instanceof NativeSnapshotSupport)
                .values());
        } catch (RuntimeException unread) {
            Blast.log("BACKUP: could not read which Docker volumes app", app.get(InstanceModel.ID), "sends while"
                + " stopped -", unread.toString());
            return List.of();
        }
    }

    /** @return "Its Docker volumes: data" for a backup of Docker volumes this Hohenheim made itself, else null */
    private static @Nullable Microcopy volumesHeld(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY));
        if (!BackupManifest.PAYLOAD_BORG_VOLUMES.equals(summary.get(BackupManifest.PAYLOAD_KEY))
                || Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_FOUND))
                || !(summary.get(InstanceBackupModel.SUMMARY_VOLUMES) instanceof List<?> names) || names.isEmpty()) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_holds_volumes").withArg("count", names.size())
            .withArg("volumes", String.join(", ", names.stream().map(String::valueOf).toList()));
    }

    /**
     * Writes how the app was held still for a backup sent inside its stop into the backup's row, says it, and says the
     * run's outcome again with it: the sending said its outcome before the app ran again.
     */
    private static void recordTaken(int backupId, SnapshotInstant.@NonNull Taken taken, @NonNull BackupRun run,
                                    @NonNull String appName) {
        Row row = Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.ID.eq(backupId))
            .first();
        if (row == null) {
            return;
        }
        Map<String, Object> summary = new LinkedHashMap<>(RawValues.map((Object) row.get(
            InstanceBackupModel.SUMMARY)));
        taken.into(summary);
        row.set(InstanceBackupModel.SUMMARY, summary);
        Models.get(InstanceBackupModel.class).save(row);
        OperationTold.tell(taken.words());
        run.outcome(doneOutcome(row, appName, run.took()));
    }

    /** @return a backup run's heading as it starts ("Backing up Shop to Offsite"); null when no storage resolves */
    public static @Nullable Microcopy runTitleOf(@NonNull Row app) {
        Target target = targetOf(app);
        return target == null ? null : HohenheimMicrocopy.INSTANCE.of("back_up_run_title")
            .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("storage", target.name());
    }

    /** @return a backup run's heading once it succeeded ("Shop is backed up to Offsite"); null when none resolves */
    public static @Nullable Microcopy runDoneTitleOf(@NonNull Row app) {
        Target target = targetOf(app);
        return target == null ? null : HohenheimMicrocopy.INSTANCE.of("back_up_run_done_title")
            .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("storage", target.name());
    }

    /** @return the storage the app's backups go to when it is a Borg repository, else null */
    public static @Nullable Row borgStorageOf(@NonNull Row app) {
        // A linked server's workload names another server's storages: never one of this server's.
        if (app instanceof HeldRow) {
            return null;
        }
        Target target = targetOf(app);
        Row storage = target == null ? null : Models.get(BackupTargetModel.class).findById(target.id());
        return BorgBackups.isBorg(storage) ? storage : null;
    }

    /**
     * The keep step of a backup run as it starts (board FO144 5a): what the keep rule will remove once this backup is
     * made, by THE calculation the Backups tab's "the next backup removes" reads ({@link BorgBackups#removedByNext}).
     *
     * @return null for a storage that is no Borg repository, or when it removes nothing
     */
    public static @Nullable Microcopy keepPlanOf(@NonNull Row app) {
        Row storage = borgStorageOf(app);
        return storage == null ? null : BorgBackups.removesNext(storage, app.get(InstanceModel.ID),
            String.valueOf((Object) app.get(InstanceModel.NAME)), Now.instant());
    }

    /**
     * The line under a backup run's heading once its snapshot was taken (board FO144 5a): that the app keeps running,
     * said only when its snapshot's record establishes that it never stopped for it.
     *
     * @param summary the backup's summary as its capture wrote it ({@link InstanceBackupModel#SUMMARY_SNAPSHOT})
     * @return null when the app did not keep running, or that is not known
     */
    public static @Nullable Microcopy leadOf(@NonNull Map<String, Object> summary, @NonNull String appName) {
        SnapshotInstant.Taken taken = SnapshotInstant.Taken.of(summary);
        return taken == null ? null : leadOf(taken, appName);
    }

    /** {@link #leadOf(Map, String)} of a snapshot just taken. */
    static @Nullable Microcopy leadOf(SnapshotInstant.@NonNull Taken taken, @NonNull String appName) {
        return keptRunning(taken) ? HohenheimMicrocopy.INSTANCE.of("back_up_run_lead").withArg("app", appName) : null;
    }

    /** @return whether a snapshot was taken while its app ran on, never stopped for it */
    private static boolean keptRunning(SnapshotInstant.@NonNull Taken taken) {
        return taken.pause() != null && taken.stopped() == null && switch (taken.pause()) {
            case LIVE, WHILE_RUNNING, PAUSED_SAVING -> true;
            case STOPPED -> false;
        };
    }

    /**
     * Outcomes a backup run stored before 2026-12-18 names, which no run says any more.
     *
     * AIDEV-NOTE: a stored run reads its outcome by key ever after, so these keys keep their words in the catalog (en
     * and nl) while such runs may be read. Spelled here so DeclaredMicrocopyKeysTest's scan fails a catalog that drops
     * them; never remove one while a stored run may name it.
     */
    public static final List<Microcopy> STORED_OUTCOMES = List.of(
        HohenheimMicrocopy.INSTANCE.of("back_up_app_now_done"),
        HohenheimMicrocopy.INSTANCE.of("back_up_done"));

    /**
     * What a finished backup run says it did (board FO144 5b): how long it took, whether the app ever stopped for it
     * as its record says (never claimed where the record does not establish it), and the backup's code.
     *
     * @param took how long the run took, null when not known (a run taken up again): then not said
     */
    public static @NonNull Microcopy doneOutcome(@NonNull Row backup, @NonNull String appName,
                                                 @Nullable Duration took) {
        List<Microcopy> said = new ArrayList<>();
        if (took != null) {
            said.add(HohenheimMicrocopy.INSTANCE.of("back_up_run_took").withArg("took", took));
        }
        SnapshotInstant.Taken taken = SnapshotInstant.Taken.of(RawValues.map(backup.get(InstanceBackupModel.SUMMARY)));
        Microcopy held = taken == null ? null : taken.pause() == null
            ? HohenheimMicrocopy.INSTANCE.of("back_up_run_not_running").withArg("app", appName)
            : keptRunning(taken) ? HohenheimMicrocopy.INSTANCE.of("back_up_run_never_stopped").withArg("app", appName)
            : taken.stopped() == null ? null
            : HohenheimMicrocopy.INSTANCE.of(taken.copied() ? "back_up_run_stopped_copied" : "back_up_run_stopped")
                .withArg("app", appName).withArg("stopped", taken.stopped());
        if (held != null) {
            said.add(held);
        }
        said.add(HohenheimMicrocopy.INSTANCE.of("back_up_run_code").withArg("backup", RecordCodes.nameUnjudged(
            InstanceBackupModel.MODEL_ID, String.valueOf((Object) backup.get(InstanceBackupModel.ID)))));
        return Microcopy.sentences(said);
    }
}
