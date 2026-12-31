package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.BackupManifest.InstanceProfile;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A copy of a running or stopped machine as a NEW app on its own host: the machine and its data disks copied by the
 * source's pool, its folders, variables and config files carried, and a record of its own with its own MAC and address.
 *
 * AIDEV-NOTE: the new record goes through the funnel restore-to-new uses (InstanceBackups.copyRecord and its
 * CopyIdentity, profileOf, restoreVariables, restoreFiles), so a copy and a restore carry, give up and say the same
 * things by one rule: the app's OWN variables, plain and secret, and its config files are carried (a generated file is
 * its declaring record's); its environment's values are not, the grouping is said (noteUnrestorableGrouping); its
 * device rows are the ones the daemon's copy holds; its schedules stay with the source and are said
 * (noteSchedulesStay). What a copy cannot carry is said in its answer's lines, as restore-to-new says its losses. Only
 * a machine whose driver copies at the daemon ({@link NativeSnapshotSupport}) is copied; the source is held for the
 * copy's span and keeps running. The record is marked landing (InstanceBackups.saveLanding) from its insert until it
 * landed, as a restore's is, and keeps what the copy made at the daemon as it makes it (LandingJournal): a failure,
 * and the boot settle of a copy a restart cut off, take the record back with exactly that
 * (InstanceBackups.abandonRestore), never a workload or volume that held one of its names before.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceCopies {

    private final @NonNull InstanceService instances;

    public InstanceCopies() {
        this(new InstanceService());
    }

    InstanceCopies(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * Copy the app as a new one on its host; an operator act.
     *
     * @param newName the copy's name, null or blank for {@code <name>-copy}
     * @return the new app, with what it does not carry and the fixed ports it gave up
     * @throws Violations {@code instance_copy_unsupported} for a machine its driver cannot copy, else naming the
     *                    failure; nothing of the copy is left behind
     */
    public InstanceBackups.@NonNull Restored copy(int sourceId, @Nullable String newName) {
        HohenheimAccess.requireOperatorOperation();
        return this.instances.operations().exclusive(sourceId, InstanceOperationLock.Contention.REFUSE,
            () -> copyLocked(sourceId, newName));
    }

    /** {@link #copy}'s body; the caller holds the source's operation lock. */
    private InstanceBackups.@NonNull Restored copyLocked(int sourceId, @Nullable String newName) {
        Resolved source = this.instances.resolve(sourceId);
        Row row = source.row();
        Microcopy computer = Computers.copyRefusal(row);
        if (computer != null) {
            throw Violations.ofForm(computer);
        }
        Microcopy beside = WriteOnceFolders.refusal(row, "volume_write_once_copy");
        if (beside != null) {
            throw Violations.ofForm(beside);
        }
        InstanceOperationGuard.requireOperable(row);
        String sourceName = String.valueOf((Object) row.get(InstanceModel.NAME));
        if (!(source.runtime() instanceof NativeSnapshotSupport machine)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_copy_unsupported")
                .withArg("name", sourceName));
        }
        int serverId = source.serverId();
        String serverName = HostModel.nameOf(serverId);
        InstanceKindHandler kind = source.handler();
        List<String> notCopied = new ArrayList<>();
        InstanceProfile profile = InstanceBackups.profileOf(row, sourceId);
        // A copy of a container that takes its image from an app would be a second container of it, as a restore's.
        if (profile.imageAppName() != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("restore_follows_app")
                .withArg("app", profile.imageAppName()));
        }
        InstanceBackups.CopyIdentity identity = InstanceBackups.CopyIdentity.of(kind,
            RawValues.map((Object) row.get(InstanceModel.SETTINGS)), serverId);
        List<Row> folders = InstanceVolumes.declaredFor(sourceId);
        Microcopy refused = InstanceBackups.destinationRefusal(serverId, kind, identity.settings(),
            InstanceDevices.installMediaOf(sourceId), !folders.isEmpty());
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        // The data disks count at their declared size, as a restore's: that is what each copied volume claims.
        long diskBytes = 0;
        for (int sizeGb : InstanceDevices.diskSizesOf(sourceId).values()) {
            diskBytes = Math.addExact(diskBytes, NativeSnapshotSupport.ExportedDisk.claimedBytes(sizeGb));
        }
        RestoreCapacity.require(serverId, GuestStoragePool.declaredIn(identity.settings()), diskBytes);
        Long folderBytes = InstanceVolumes.usedBytesAll(sourceId, serverName);
        RestoreCapacity.requireVolumeStorageForNew(serverId, kind, folderBytes == null ? 0 : folderBytes);
        noteWhatStays(sourceId, sourceName, source, notCopied);

        Row record = InstanceBackups.copyRecord(newName != null && !newName.isBlank() ? newName
                : sourceName + "-copy", row.get(InstanceModel.KIND), identity, serverId,
            row.get(InstanceModel.RUNTIME_IMAGE_ID), InstanceBackups.localTemplateId(profile, notCopied), profile, null,
            sourceId, notCopied);
        LandingJournal.begin(record);
        InstanceBackups.saveLanding(record);
        int newId = record.get(InstanceModel.ID);
        Path staging = InstanceBackups.stagingRoot().resolve("copy-" + sourceId + "-" + UtcStamp.now());
        List<Microcopy> placed;
        try {
            HohenheimAccess.grantCreatorManage(InstanceModel.MODEL_ID, newId, TenantWrites.acting());
            placed = land(source, machine, profile, folders, record, newId, staging, notCopied);
            InstanceBackups.landed(newId);
        } catch (RuntimeException failed) {
            new InstanceBackups(this.instances).abandonRestore(newId, failed);
            throw failed;
        } finally {
            FileTrees.deleteQuietly(staging);
        }
        History.event(Models.get(InstanceModel.class), newId, Change.fact(HohenheimActivityAction.CLONED,
            Map.of(HohenheimActivityAction.ORIGINAL_KEY, new RecordRef(InstanceModel.MODEL_ID,
                String.valueOf(sourceId)))));
        InstanceBackups.Restored copied = new InstanceBackups.Restored(newId, List.copyOf(notCopied),
            identity.moved(), null, null, placed);
        Blast.log("COPY: copied instance", sourceId, "as NEW instance", newId, "- not carried:",
            copied.describeLosses());
        return copied;
    }

    /**
     * Land the copy in the record just made: its variables, config files and folders first, then the machine at the
     * daemon inside the record's window, which starts it through the ordinary deploy.
     *
     * @return each folder that went on another area than its source's, said by name (InstanceVolumes.declareLanded)
     * @throws Violations naming the failure; the caller takes the record back
     */
    private @NonNull List<Microcopy> land(@NonNull Resolved source, @NonNull NativeSnapshotSupport machine,
                                          @NonNull InstanceProfile profile, @NonNull List<Row> folders,
                                          @NonNull Row record, int newId, @NonNull Path staging,
                                          @NonNull List<String> notCopied) {
        int sourceId = source.row().get(InstanceModel.ID);
        String serverName = HostModel.nameOf(source.serverId());
        InstanceBackups.restoreVariables(newId, profile);
        InstanceBackups.restoreFiles(newId, profile, notCopied);
        List<Microcopy> placed = new ArrayList<>();
        for (Row folder : folders) {
            // A folder not kept is copied as its declaration, empty: hold() takes none of its files.
            InstanceVolumes.Landed landed = InstanceVolumes.declareLanded(newId, folder.get(InstanceVolumeModel.NAME),
                folder.get(InstanceVolumeModel.CONTAINER_PATH), folder.get(InstanceVolumeModel.QUOTA_BYTES),
                Boolean.TRUE.equals(folder.get(InstanceVolumeModel.EXCLUSIVE)),
                folder.get(InstanceVolumeModel.IN_PLACE), InstanceVolumes.kept(folder), folder);
            InstanceVolumes.markManaged(landed.row(), Boolean.TRUE.equals(folder.get(InstanceVolumeModel.MANAGED)));
            if (landed.said() != null) {
                placed.add(landed.said());
            }
        }
        boolean extraNics = !InstanceDevices.extraNicsOf(sourceId).isEmpty();
        Resolved resolved = this.instances.resolve(newId);
        try {
            InstanceMaintenanceWindow.run(this.instances, resolved,
                new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING, false,
                    InstanceModel.STATUS_STOPPED, true, InstanceMaintenanceWindow.Failure.HOLD_ERROR),
                () -> {
                    InstanceBackups.requireRematerialized(profile, newId);
                    // The folders as one instant left them, read while the source runs on; they land BEFORE the
                    // machine, whose folder devices the daemon validates as the copy is made.
                    if (!folders.isEmpty()) {
                        Map<String, Path> contents = new LinkedHashMap<>();
                        try (InstanceVolumes.Held held = InstanceVolumes.hold(sourceId, serverName, "copy")) {
                            Path into = Files.createDirectories(staging);
                            for (InstanceVolumes.Archived folder : held.archive(into, RestoreCapacity.roomIn(into))) {
                                contents.put(folder.name(), folder.file());
                            }
                        }
                        InstanceVolumes.restoreAll(newId, serverName, contents,
                            resolved.handler().volumeOwnerUid(newId, serverName));
                    }
                    // The disks get their rows FIRST, as a restore's do; what the daemon makes for them is noted as
                    // the copy makes it, and that note is what a take-back removes.
                    Map<String, Integer> diskSizes = InstanceDevices.diskSizesOf(sourceId);
                    InstanceDevices.recordRestoredDisks(newId, diskSizes);
                    InstanceSpec spec = resolved.spec().withDataDisksGb(diskSizes).withPreallocatedPorts(
                        PortPublications.reserve(newId, resolved.serverId(), resolved.spec().publications()));
                    InstanceDevices.recordImportedDevices(newId, machine.copyFrom(source.spec(), spec, extraNics,
                        LandingJournal.noting(resolved.row())));
                });
        } catch (IOException error) {
            throw HohenheimViolations.instanceRefusal("instance_copy_failed", record, error);
        }
        return placed;
    }

    /**
     * Name in {@code notCopied} what stays with the source or is shared with it: its snapshots and backups, its
     * databases, the addresses pointing at it, and the identities the guest keeps inside itself.
     *
     * AIDEV-NOTE: English operator diagnostics, the Restored.notRestored rule: they name records and keys of this
     * controller. The MAC and the address are the copy's own (the daemon mints a MAC, eth0 takes no pin of the
     * source's, a fixed MAC another machine holds is given up by CopyIdentity), and a fixed host port already held
     * becomes one the host picks; those need no line beyond CopyIdentity's.
     */
    private static void noteWhatStays(int sourceId, @NonNull String sourceName, @NonNull Resolved source,
                                      @NonNull List<String> notCopied) {
        long snapshots = Models.get(InstanceSnapshotModel.class).find()
            .where(InstanceSnapshotModel.INSTANCE_ID.eq(sourceId)).count();
        long backups = Models.get(InstanceBackupModel.class).find()
            .where(InstanceBackupModel.INSTANCE_ID.eq(sourceId)).count();
        if (snapshots + backups > 0) {
            notCopied.add(snapshots + " snapshot(s) and " + backups + " backup(s): they stay with " + sourceName
                + "; the copy starts with none of its own");
        }
        int databases = InstanceDatabaseLinks.credentialGenerations(sourceId).size();
        if (databases > 0) {
            notCopied.add(databases + " attached database(s): they stay attached to " + sourceName + " only; attach"
                + " the copy's own");
        }
        notCopied.add("sites and the game address of " + sourceName + ": they keep pointing at it; point one at the"
            + " copy on its Configuration");
        notCopied.add("SSH host keys: the copy holds the same ones as " + sourceName + " until the guest makes new"
            + " ones (cloud-init does at the first boot of a new instance)");
        if (VmKind.ID.toString().equals(source.row().get(InstanceModel.KIND))) {
            notCopied.add("a machine-id of its own: a virtual machine's files cannot be written while it is stopped,"
                + " so the copy keeps " + sourceName + "'s /etc/machine-id; give it a new one inside it");
        }
    }
}
