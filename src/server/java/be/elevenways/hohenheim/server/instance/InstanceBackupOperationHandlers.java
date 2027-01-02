package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.instance.InstanceBackupOperations.RestoreInput;
import be.elevenways.hohenheim.instance.InstanceBackupOperations.Restored;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.Authorizer;
import be.elevenways.zenit.server.operation.InputScope;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The handlers of both restores, the backup delete and the copy of an app, which lands a new app as restore-to-new
 * does, attached once per JVM; {@link #init()} only forces the class to load before boot verifies every operation has
 * its handler.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceBackupOperationHandlers {

    static {
        OperationHandlers.attach(InstanceBackupOperations.RESTORE_BACKUP)
            .applies(InstanceBackupModel::isRestorable)
            .inputScope(InstanceBackupOperationHandlers::destinations)
            // A path put back as a copy writes beside the app's files (ruling B5); a new app is a backup's work.
            .authorize((backup, input, access) -> (input != null && input.path() != null
                ? InstanceBackupOperationHandlers.<RestoreInput>onBackupInstance(HohenheimCapabilities.BACKUPS,
                    HohenheimCapabilities.FILES_WRITE)
                : InstanceBackupOperationHandlers.<RestoreInput>onBackupInstance(HohenheimCapabilities.BACKUPS))
                .refuse(backup, input, access))
            // A guest's restore names what comes back, whole (FO144 5b's named steps).
            .namesStep("restore", (backup, input) -> backup == null ? null
                : InstanceBackups.guestRestoreStepOf(backup, false))
            .handle(InstanceBackupOperationHandlers::restore);
        OperationHandlers.attach(InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE)
            .applies(backup -> InstanceBackupModel.isRestorable(backup)
                && backup.get(InstanceBackupModel.INSTANCE_ID) != null && InstanceBackups.restorableInPlace(backup))
            // One path inside a folder destroys nothing (it is kept aside): backups and files.write, ruling B5.
            .authorize((backup, input, access) -> (input != null && BackupPathRestores.namesAPath(input.path())
                ? InstanceBackupOperationHandlers.<InstanceBackupOperations.InPlaceInput>onBackupInstance(
                    HohenheimCapabilities.BACKUPS, HohenheimCapabilities.FILES_WRITE)
                : InstanceBackupOperationHandlers.<InstanceBackupOperations.InPlaceInput>onBackupInstance(
                    HohenheimCapabilities.DESTROY, HohenheimCapabilities.BACKUPS))
                .refuse(backup, input, access))
            .namesStep("restore", (backup, input) -> backup == null ? null
                : InstanceBackups.inPlaceStepOf(backup))
            .handle(InstanceBackupOperationHandlers::restoreInPlace);
        OperationHandlers.attach(InstanceBackupOperations.DELETE_BACKUP)
            .handle(InstanceBackupOperationHandlers::delete);
        // A machine whose driver copies at its daemon, and that is no generated row; the operator gate admits the rest.
        // The lane each app's driver offers is asked for every judged app at once: their hosts are read in one go.
        OperationHandlers.attach(InstanceOperations.COPY).source(InstanceOperationHandlers.SUBJECTS)
            .applies(Applicability.batch((instances, access, source) -> {
                List<Boolean> copied = InstanceKinds.offering(instances, WorkloadLane.MACHINE_COPY);
                List<Boolean> applies = new ArrayList<>();
                for (int at = 0; at < instances.size(); at++) {
                    Row instance = instances.get(at);
                    applies.add(InstanceOperationHandlers.authored(instance) && copied.get(at)
                        && !InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND)));
                }
                return applies;
            }))
            // An app it does not apply to is named and refused in words, never "nothing here is named" (R9).
            .notApplicable(InstanceBackupOperationHandlers::copyRefusal)
            .handle(InstanceBackupOperationHandlers::copy);
        // A backup's read says how long it took in the duration's own words, never its two stamps.
        RecordReadLines.register(InstanceBackupModel.MODEL_ID, InstanceBackupOperationHandlers.class,
            Set.of(InstanceBackupModel.STARTED_AT.getName(), InstanceBackupModel.FINISHED_AT.getName()),
            InstanceBackupOperationHandlers::tookLines);
    }

    private InstanceBackupOperationHandlers() {
    }

    /**
     * @return per backup, the line saying how long it took and the one saying how its app was held still for its
     *     snapshot; no took line for one still uploading or settled at boot, whose end is unknown, yet keyed so its
     *     raw stamps stay out of the read too; an application's restorable backup says what each restore brings back
     *     and what it does not, as their confirmations do
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> tookLines(@NonNull Collection<String> keys,
                                                                              @NonNull AccessContext reader) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) ids.add(Integer.valueOf(key));
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.in(ids)).all()) {
            Duration took = InstanceBackupModel.took(backup);
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (took != null) {
                said.add(new RecordReadLines.Line("took",
                    reader.text(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_took").withArg("took", took))));
            }
            SnapshotInstant.Taken taken = SnapshotInstant.Taken.of(RawValues.map(
                (Object) backup.get(InstanceBackupModel.SUMMARY)));
            if (taken != null) {
                said.add(new RecordReadLines.Line("snapshot", reader.text(taken.words())));
            }
            Microcopy held = InstanceBackups.heldWords(backup);
            if (held != null) {
                said.add(new RecordReadLines.Line("holds", reader.text(held)));
            }
            List<Microcopy> neverChanging = WriteOnceFolders.heldWords(backup);
            if (!neverChanging.isEmpty()) {
                said.add(new RecordReadLines.Line(InstanceBackupModel.SUMMARY_WRITE_ONCE, reader.text(
                    Microcopy.list(neverChanging))));
            }
            List<String> notKept = InstanceBackupModel.notKeptOf(backup);
            if (!notKept.isEmpty()) {
                said.add(new RecordReadLines.Line(InstanceBackupModel.SUMMARY_NOT_KEPT, reader.text(
                    HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_not_kept").withArg("names", String.join(", ",
                        notKept)))));
            }
            if (InstanceBackupModel.isRestorable(backup)) {
                Microcopy toNew = InstanceBackups.restoreToNewWords(backup);
                if (toNew != null) {
                    said.add(new RecordReadLines.Line("restore_new", reader.text(toNew)));
                }
                Microcopy inPlace = InstanceBackups.restoreInPlaceWords(backup);
                if (inPlace != null) {
                    said.add(new RecordReadLines.Line("restore_in_place", reader.text(inPlace)));
                }
            }
            lines.put(String.valueOf((Object) backup.get(InstanceBackupModel.ID)), said);
        }
        return lines;
    }

    /** AIDEV-NOTE: only restore prerequisites become final reports; later violations can follow a write. */
    private static @NonNull InstanceBackups restoreRun() {
        return new InstanceBackups(new InstanceService(), refused -> {
            String path = refused.all().size() == 1 ? refused.all().getFirst().path() : "";
            return new DomainRefusal(HohenheimRefusalReason.BACKUP_RESTORE_REFUSED, refused.getMessage(),
                path.isEmpty() ? null : path, StoredRefusalWords.wordsOf(refused)).asFinalReport();
        });
    }

    /** Loads the class, attaching the handler; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    /**
     * Admits an operator, or a caller holding every one of {@code capabilities} on the backup's instance; anyone else
     * is refused with the instance tier's uniform refusal, so no surface becomes a capability oracle.
     *
     * AIDEV-NOTE: the service asks again underneath (InstanceBackups' tenant gates, requireDestroyPermitted), so an
     * entry that reaches it without this pipeline is gated the same.
     */
    private static <I> @NonNull Authorizer<Row, I> onBackupInstance(@NonNull String... capabilities) {
        return (backup, input, access) -> {
            if (HohenheimAccess.isAdmin(access)) {
                return null;
            }
            Integer instanceId = backup.get(InstanceBackupModel.INSTANCE_ID);
            for (String capability : capabilities) {
                if (!HohenheimAccess.hasInstanceCapability(access, instanceId, capability)) {
                    return new DomainRefusal(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED, "restoring backup "
                        + backup.get(InstanceBackupModel.ID) + " needs " + capability + " on its instance");
                }
            }
            return null;
        };
    }

    /** Removes the artifact from its target and the row; the activity row names the act. */
    private static @NonNull Integer delete(@NonNull OperationCall<Row, Void> call) {
        Integer id = call.subject().get(InstanceBackupModel.ID);
        new InstanceBackups().delete(id);
        return 1;
    }

    /**
     * The restore's host pick, scoped to this backup: every host, those the restore's gate refuses shown disabled
     * with the gate's own words (the Migrate page's shape), blank left to placement. A tenant is offered no host, as
     * on the create form: its restore lands on the instance's own host whatever it submits.
     */
    private static @NonNull InputScope destinations(@Nullable Row backup, @NonNull FormSpec declared,
                                                    @Nullable AccessContext access) {
        List<FieldOption<String>> options = new ArrayList<>();
        if (backup != null && access != null && HohenheimAccess.isAdmin(access)) {
            for (InstanceBackups.Destination destination : InstanceBackups.destinationsFor(backup)) {
                FieldOption<String> option = FieldOption.of(String.valueOf(destination.serverId()),
                    Microcopy.literal(destination.name()));
                options.add(destination.refusal() == null ? option
                    : option.disabledBecause(destination.refusal()));
            }
        }
        FormEntry host = InstanceBackupOperations.RESTORE_HOST;
        return InputScope.of(declared.replacing(Map.of(host.name(),
            OperationForms.recordChoice(host.name(), HohenheimMicrocopy.INSTANCE_FROM_TEMPLATE.of("host"),
                InstanceBackupOperations.RESTORE_HOST_HELP, HostModel.MODEL_ID, OptionSource.of(options), false))));
    }

    /**
     * Restores to a new instance; the run leads to it and its step says what did not come back. With a path, puts
     * that path of a Borg backup back as a copy beside the present one, in the backup's own app.
     */
    private static @NonNull Restored restore(@NonNull OperationCall<Row, RestoreInput> call) {
        String path = call.input() == null ? null : call.input().path();
        if (path != null) {
            BackupPathRestores.Restored copied = BackupPathRestores.copy(call.subject().get(InstanceBackupModel.ID),
                path);
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_path_copy")
                .withArg("path", path).withArg("at", copied.at())
                .withArg("backup", InstanceBackupModel.title(call.subject())));
            return new Restored(call.subject().get(InstanceBackupModel.INSTANCE_ID), null, null);
        }
        Integer serverId = call.input() == null ? null : call.input().host();
        InstanceBackups.Restored outcome = restoreRun().restoreToNew(
            call.subject().get(InstanceBackupModel.ID), null, serverId);
        return answered(call, outcome, "restored_new");
    }


    /**
     * The words a run that made a new app leaves: {@code <key>} naming it, {@code <key>_partial} with what it does not
     * carry, then the fixed ports it gave up.
     */
    private static @NonNull Microcopy told(@NonNull Restored restored, @NonNull String key) {
        Microcopy told = restored.missing() != null
            ? HohenheimMicrocopy.INSTANCE_BACKUP.of(key + "_partial")
                .withArg("id", restored.instanceId())
                .withArg("missing", restored.missing())
            : HohenheimMicrocopy.INSTANCE_BACKUP.of(key).withArg("id", restored.instanceId());
        return restored.movedPorts() == null ? told
            : HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_new_ports_moved").withArg("told", told)
                .withArg("ports", restored.movedPorts());
    }

    /** Copies the app as a new one; the run leads to it and its step says what the copy does not carry. */
    private static @NonNull Restored copy(@NonNull OperationCall<Row, InstanceOperations.CopyInput> call) {
        InstanceBackups.Restored outcome = new InstanceCopies().copy(call.subject().get(InstanceModel.ID),
            call.input() == null ? null : call.input().name());
        return answered(call, outcome, "copied_new");
    }

    /** Attaches the new app to the run, says its step in {@code key}'s words and answers it. */
    private static @NonNull Restored answered(@NonNull OperationCall<?, ?> call,
                                              InstanceBackups.@NonNull Restored outcome, @NonNull String key) {
        Row created = Models.get(InstanceModel.class).findById(outcome.instanceId());
        if (created != null) {
            call.attachSubject(InstanceOperations.INSTANCE, created);
        }
        Restored restored = new Restored(outcome.instanceId(), outcome.complete() ? null : outcome.describeLosses(),
            outcome.movedPorts().isEmpty() ? null : String.join(", ", outcome.movedPorts()));
        if (outcome.poolMoved() != null) {
            // Its own step: the copy is on another pool than its backup named (InstancePlacement.poolOnArrival).
            call.reportStepDone(outcome.poolMoved());
        }
        // Each its own step: a folder that went on another area than its source's, and why (declareLanded).
        outcome.foldersPlaced().forEach(call::reportStepDone);
        if (outcome.foldersLeft() != null) {
            // Its own step: the folders the backup carries that the new app does not get.
            call.reportStepDone(outcome.foldersLeft());
        }
        RestoreWaits.Waits waits = created == null ? null : RestoreWaits.stored(created);
        if (waits != null) {
            // Its own step: made and not started, what it waits for and the calls that follow (RestoreWaits).
            call.reportStepDone(RestoreWaits.words(created, waits));
        }
        call.reportStepDone(told(restored, key));
        return restored;
    }

    /**
     * Checks the backup can be read, backs the instance up, then restores the backup onto it, or one kept folder of
     * it: the first step says the check held, the second names the backup taken first, as the way back when no start
     * proved the restored data; a step names the folders the app owns that a Borg backup leaves standing.
     */
    private static @NonNull Integer restoreInPlace(
            @NonNull OperationCall<Row, InstanceBackupOperations.InPlaceInput> call) {
        Row backup = call.subject();
        String folder = call.input() == null ? null : call.input().path();
        if (BackupPathRestores.namesAPath(folder)) {
            return restorePathHere(call, backup, Objects.requireNonNull(folder));
        }
        // The folder's own path as the backup's Files tab shows it is that folder.
        if (folder != null && folder.startsWith("/data/")) {
            folder = folder.substring("/data/".length()).replaceAll("/+$", "");
        }
        InstanceBackups.InPlace restored = restoreRun().restoreInPlace(backup.get(InstanceBackupModel.ID), folder,
            () -> call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_checked")
                .withArg("at", InstanceBackupModel.title(backup))));
        int before = restored.before();
        Row taken = Models.get(InstanceBackupModel.class).findById(before);
        Microcopy beforeTitle = taken != null ? InstanceBackupModel.title(taken) : Microcopy.literal("#" + before);
        if (!restored.kept().isEmpty()) {
            Integer wayBack = restored.wayBack();
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_in_place_kept")
                .withArg("at", InstanceBackupModel.title(backup)).withArg("before", beforeTitle)
                .withArg("folders", String.join(", ", restored.kept()))
                .withArg("way_back", RecordCodes.nameUnjudged(InstanceSnapshotModel.MODEL_ID,
                    String.valueOf(wayBack))));
        }
        SandboxFolders.PutBackFolders folders = restored.folders();
        if (folders == null && !restored.kept().isEmpty()) {
            return before;
        }
        if (folders != null) {
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_in_place_folders")
                .withArg("at", InstanceBackupModel.title(backup)).withArg("before", beforeTitle)
                .withArg("folders", String.join(", ", folders.folders())));
            if (!folders.usesLeft().isEmpty()) {
                call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_folder_uses_left")
                    .withArg("uses", String.join(", ", folders.usesLeft())));
            }
            return before;
        }
        if (!restored.unconfirmed().isEmpty()) {
            // Neither a success nor a failure: the start on the restored volumes could not be established.
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_in_place_unknown")
                .withArg("at", InstanceBackupModel.title(backup)).withArg("before", beforeTitle)
                .withArg("kept", String.join(", ", restored.unconfirmed())));
            return before;
        }
        if (!restored.unbacked().isEmpty()) {
            // A stopped app never started: its copies are kept for the backup before, not found complete.
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_in_place_unbacked")
                .withArg("at", InstanceBackupModel.title(backup)).withArg("before", beforeTitle)
                .withArg("kept", String.join(", ", restored.unbacked())));
            return before;
        }
        call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of(restored.proven() ? "restored_in_place"
                : "restored_in_place_unproven")
            .withArg("at", InstanceBackupModel.title(backup)).withArg("before", beforeTitle));
        if (!restored.notRestored().isEmpty()) {
            // Its own step: what a guest's swap did not put back (its own snapshots, device nodes).
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_in_place_left")
                .withArg("left", String.join("; ", restored.notRestored())));
        }
        return before;
    }

    /**
     * Puts one path of a Borg backup back where it stood (board FO144 4e): the first step says the checks held, the
     * second where it stands now, the fresh backup taken first and where the present one was kept.
     */
    private static @NonNull Integer restorePathHere(
            @NonNull OperationCall<Row, InstanceBackupOperations.InPlaceInput> call, @NonNull Row backup,
            @NonNull String path) {
        BackupPathRestores.Restored restored = BackupPathRestores.here(new InstanceService(), restoreRun(),
            backup.get(InstanceBackupModel.ID), path,
            () -> call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_checked")
                .withArg("at", InstanceBackupModel.title(backup))));
        if (restored.before() == null) {
            call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_path_new")
                .withArg("path", path).withArg("at", restored.at()).withArg("backup", InstanceBackupModel.title(backup)));
            return backup.get(InstanceBackupModel.ID);
        }
        Row taken = Models.get(InstanceBackupModel.class).findById(restored.before());
        call.reportStepDone(HohenheimMicrocopy.INSTANCE_BACKUP.of("restored_path_here")
            .withArg("path", path).withArg("at", restored.at()).withArg("backup", InstanceBackupModel.title(backup))
            .withArg("kept", Objects.requireNonNullElse(restored.keptAs(), ""))
            .withArg("before", taken != null ? InstanceBackupModel.title(taken)
                : Microcopy.literal("#" + restored.before())));
        return restored.before();
    }

    /** The refusal naming an app no copy is made of: generated rows stay unnamed, as their other refusals do. */
    private static @NonNull DomainRefusal copyRefusal(@NonNull Row instance) {
        Integer id = instance.get(InstanceModel.ID);
        if (!InstanceOperationHandlers.authored(instance)) {
            return new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "instance " + id + " is generated");
        }
        String app = RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + instance.get(InstanceModel.NAME);
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "instance " + id
            + " is of a kind no copy is made of", HohenheimMicrocopy.VIOLATIONS.of("instance_copy_unsupported")
            .withArg("name", app));
    }
}
