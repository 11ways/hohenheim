package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What a landing copy made at its server, kept on its new record as it makes it ({@link InstanceModel#LANDING_MADE}),
 * so its take-back, in process and at boot, removes exactly that and never a workload or volume it found there.
 *
 * AIDEV-NOTE: a record whose journal is begun is taken back by it alone (InstanceService.destroy): the ordinary
 * destroy's walk over the handle and the device rows would remove a stranger that held a name before the copy (R2/R3,
 * 2026-12-04: a refused copy destroyed the instance at its handle, and failed at every boot on a foreign volume). One
 * line per object, "workload HANDLE" or "volume POOL NAME"; Incus names hold no spaces. A line of another shape fails
 * the take-back closed: nothing is removed and the record stays.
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

    /** Ends the journal of a record that landed: from then on it is an ordinary app. */
    static void end(int instanceId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.LANDING_MADE, (Object) null).updateAll();
    }

    /** @return the notes a copy writes onto the record {@code instanceId}, each kept before it returns */
    static NativeSnapshotSupport.@NonNull Made noting(int instanceId) {
        return new NativeSnapshotSupport.Made() {
            @Override
            public void workload(@NonNull String handle) {
                append(instanceId, WORKLOAD + " " + handle);
            }

            @Override
            public void volume(NativeSnapshotSupport.@NonNull MadeVolume volume) {
                append(instanceId, VOLUME + " " + volume.pool() + " " + volume.name());
            }
        };
    }

    /**
     * Removes at the server exactly what the record's journal names.
     *
     * @throws IOException when its server cannot copy machines any more, a line cannot be read, or the daemon refuses
     */
    static void takeBack(@NonNull Resolved resolved) throws IOException {
        String journal = String.valueOf((Object) resolved.row().get(InstanceModel.LANDING_MADE));
        String workload = null;
        List<NativeSnapshotSupport.MadeVolume> volumes = new ArrayList<>();
        for (String line : journal.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split(" ");
            if (parts.length == 2 && WORKLOAD.equals(parts[0])) {
                workload = parts[1];
            } else if (parts.length == 3 && VOLUME.equals(parts[0])) {
                volumes.add(new NativeSnapshotSupport.MadeVolume(parts[1], parts[2]));
            } else {
                throw new IOException("The record of what app " + resolved.row().get(InstanceModel.ID)
                    + " made holds a line it cannot read, so nothing was taken back: " + line);
            }
        }
        if (workload == null && volumes.isEmpty()) {
            return;
        }
        if (!(resolved.runtime() instanceof NativeSnapshotSupport support)) {
            throw new IOException("The server of app " + resolved.row().get(InstanceModel.ID) + " no longer copies"
                + " machines, so what its copy made there was not taken back: " + journal);
        }
        support.takeBack(workload, volumes);
    }

    private static void append(int instanceId, @NonNull String line) {
        Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        String journal = row == null ? "" : Objects.requireNonNullElse(row.get(InstanceModel.LANDING_MADE), "");
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.LANDING_MADE, journal.isEmpty() ? line : journal + "\n" + line).updateAll();
    }
}
