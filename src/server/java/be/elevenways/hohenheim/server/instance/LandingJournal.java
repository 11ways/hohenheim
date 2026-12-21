package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.LandingCreateSupport;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What a new app's landing (a copy, a restore to a new app, a move's arrival) made at its server, kept on its new
 * record as it makes it ({@link InstanceModel#LANDING_MADE}), so its take-back, in process and at boot, removes exactly
 * that and never a workload or volume it found there.
 *
 * AIDEV-NOTE: a record whose journal is begun is taken back by it alone (InstanceService.destroy): the ordinary
 * destroy's walk over the handle and the device rows would remove a stranger that held a name before the landing
 * (R2/R3, 2026-12-04: a refused copy destroyed the instance at its handle, and failed at every boot on a foreign
 * volume; G2: a restore to a new app did the same). Lines in RecordJournal's format, "workload HANDLE",
 * "volume POOL NAME", or "volume NAME" for a volume of no pool. A line of another shape fails the take-back closed:
 * nothing is removed and the record stays. A move's arrival keeps it until the move's own landed step committed
 * (InstanceBackups.restoreMoved), so a failed or cut-off arrival is taken back by it too. An application's restore
 * keeps none: it lands its releases through ApplicationReleases, whose destroy removes them by their own records.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class LandingJournal {

    private static final String WORKLOAD = "workload";
    private static final String VOLUME = "volume";

    private LandingJournal() {
    }

    /** Begins the journal on a new record before its insert: from then on it is taken back by its journal alone. */
    static void begin(@NonNull Row record) {
        record.set(InstanceModel.LANDING_MADE, "");
    }

    /** @return whether the record is taken back by its journal */
    static boolean journaled(@NonNull Row row) {
        return row.get(InstanceModel.LANDING_MADE) != null;
    }

    /**
     * @param payload the backup payload the landing restores ({@link BackupManifest#payload()})
     * @return whether {@code runtime} lands that payload noting what it makes: a whole machine's import, a guest made
     *         empty to be filled from a repository, or a volume lane's create
     */
    static boolean lands(@NonNull InstanceRuntime runtime, @NonNull String payload) {
        return BackupManifest.PAYLOAD_INSTANCE_EXPORT.equals(payload) || BackupManifest.PAYLOAD_BORG_GUEST.equals(payload)
            ? runtime instanceof NativeSnapshotSupport : runtime instanceof LandingCreateSupport;
    }

    /** Ends the journal of a record that landed: from then on it is an ordinary app. */
    static void end(int instanceId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.LANDING_MADE, (Object) null).updateAll();
    }

    /** @return the notes a landing writes onto the record {@code row}, each kept before it returns */
    static LandingSupport.@NonNull Made noting(@NonNull Row row) {
        if (!journaled(row)) {
            return LandingSupport.Made.UNNOTED;
        }
        return notingInto(row.get(InstanceModel.ID), InstanceModel.LANDING_MADE, WORKLOAD, VOLUME);
    }

    /**
     * @param column       the record's journal the notes go into
     * @param workloadKind the word a workload's line starts with there
     * @param volumeKind   the word a volume's line starts with there, its values read back by {@link #volumeOf}
     * @return notes of what is made at the daemon, written into the record's journal, each kept before it returns
     */
    static LandingSupport.@NonNull Made notingInto(int instanceId, @NonNull TextField column,
                                                   @NonNull String workloadKind, @NonNull String volumeKind) {
        return new LandingSupport.Made() {
            @Override
            public void workload(@NonNull String handle) {
                RecordJournal.append(instanceId, column, workloadKind, handle);
            }

            @Override
            public void volume(LandingSupport.@NonNull MadeVolume volume) {
                RecordJournal.append(instanceId, column, volumeKind, words(volume));
            }

            @Override
            public void notWorkload(@NonNull String handle) {
                RecordJournal.withdraw(instanceId, column, workloadKind, handle);
            }

            @Override
            public void notVolume(LandingSupport.@NonNull MadeVolume volume) {
                RecordJournal.withdraw(instanceId, column, volumeKind, words(volume));
            }
        };
    }

    private static @NonNull String words(LandingSupport.@NonNull MadeVolume volume) {
        return volume.pool() == null ? volume.name() : volume.pool() + " " + volume.name();
    }

    /** @return the volume a line's values ({@code line.values(2)}) name, null for values of another shape */
    static LandingSupport.@Nullable MadeVolume volumeOf(@NonNull List<String> values) {
        return switch (values.size()) {
            case 1 -> new LandingSupport.MadeVolume(null, values.getFirst());
            case 2 -> new LandingSupport.MadeVolume(values.get(0), values.get(1));
            default -> null;
        };
    }

    /** @return whether the record's landing journal notes the daemon volume {@code name} as made by its landing */
    static boolean notesVolume(@NonNull Row row, @NonNull String name) {
        return notesVolume(row.get(InstanceModel.LANDING_MADE), VOLUME, name);
    }

    /** @return whether {@code journal} notes the daemon volume {@code name}, of no pool, in a line of {@code kind} */
    static boolean notesVolume(@Nullable String journal, @NonNull String kind, @NonNull String name) {
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            LandingSupport.MadeVolume volume = kind.equals(line.kind()) ? volumeOf(line.values(2)) : null;
            if (volume != null && volume.pool() == null && volume.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes at the server exactly what the record's journal names.
     *
     * @return the container it removed, null when the landing made none (a container of the name it did not make stays)
     * @throws IOException when its server cannot take a landing back any more, a line cannot be read, or the daemon
     *                     refuses
     */
    static @Nullable String takeBack(@NonNull Resolved resolved) throws IOException {
        String journal = resolved.row().get(InstanceModel.LANDING_MADE);
        String workload = null;
        List<LandingSupport.MadeVolume> volumes = new ArrayList<>();
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            List<String> values = line.values(2);
            LandingSupport.MadeVolume volume = VOLUME.equals(line.kind()) ? volumeOf(values) : null;
            if (WORKLOAD.equals(line.kind()) && values.size() == 1) {
                workload = values.getFirst();
            } else if (volume != null) {
                volumes.add(volume);
            } else {
                throw new IOException("The record of what app " + resolved.row().get(InstanceModel.ID)
                    + " made holds a line it cannot read, so nothing was taken back: " + line);
            }
        }
        if (workload == null && volumes.isEmpty()) {
            return null;
        }
        if (!(resolved.runtime() instanceof LandingSupport support)) {
            throw new IOException("The server of app " + resolved.row().get(InstanceModel.ID) + " no longer takes"
                + " back what a landing made, so what it made there was not taken back: " + journal);
        }
        support.takeBack(workload, volumes);
        return workload;
    }
}
