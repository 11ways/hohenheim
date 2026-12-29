package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.cluster.ToldStates;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Where the updates of each machine of this server stand, told to its master at once: what moves the System tab the
 * master draws of it, which then reads the tab itself here (SystemHeld).
 *
 * AIDEV-NOTE: marks and no content: the newest install, how it stands and how long its story is, when the machine
 * was last read, and which of its services stay away or failed. Declared over the installs' schema, whose values it
 * tells. Three reads however many servers. An older side of a link ignores the kind. Localized content: none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemStates {

    /** The kind they are offered and kept under. */
    public static final Identifier KIND = HohenheimIds.id("system_state");

    private static final AtomicBoolean HEARD = new AtomicBoolean();

    private SystemStates() {
    }

    /** Offers them to this server's master, once however often the cluster handlers install. */
    public static void declare() {
        if (!SharedStates.declares(KIND)) {
            SharedStates.declare(KIND, SystemStates.class, SystemUpdateRunModel.SCHEMA, SystemStates::entries);
        }
        if (HEARD.compareAndSet(false, true)) {
            ToldStates.movedBy(Models.get(SystemUpdateRunModel.class), KIND);
            ToldStates.movedBy(Models.get(ServerSystemModel.class), KIND);
        }
    }

    /** @return one entry per machine that was read or installed on, by its key */
    private static @NonNull List<SharedRow> entries() {
        Map<String, Row> machines = new LinkedHashMap<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            machines.putIfAbsent(ServerMachines.keyOf(server), server);
        }
        Map<String, Row> stored = SystemUpdates.storedOf(machines.keySet());
        Map<String, Row> newest = SystemUpdates.newestOf(machines.keySet());
        List<SharedRow> entries = new ArrayList<>();
        machines.forEach((machine, server) -> {
            Row system = stored.get(machine);
            Row run = newest.get(machine);
            if (system == null && run == null) {
                return;
            }
            Instant read = system == null ? null : system.get(ServerSystemModel.READ_AT);
            Map<String, Object> marks = new LinkedHashMap<>();
            marks.put("host", server.get(HostModel.ID));
            marks.put("read", read == null ? null : read.toEpochMilli());
            marks.put("tried", system == null || system.get(ServerSystemModel.TRIED_AT) == null ? null
                : system.get(ServerSystemModel.TRIED_AT).toEpochMilli());
            Instant restarting = SystemStarts.restartingSince(system);
            marks.put("rereading", SystemStarts.stale(system));
            marks.put("restarting", restarting == null ? null : restarting.toEpochMilli());
            marks.put("services", system == null ? null : system.get(ServerSystemModel.SERVICES));
            marks.put("failed", system == null ? null : system.get(ServerSystemModel.FAILED_SINCE));
            marks.put("run", run == null ? null : run.get(SystemUpdateRunModel.ID));
            marks.put("outcome", run == null ? null : run.get(SystemUpdateRunModel.OUTCOME));
            marks.put("said", run == null ? 0 : SystemUpdates.storyOf(run).size());
            entries.add(new SharedRow(machine, null, server.get(HostModel.NAME), Zenit.DRY.toJson(marks)));
        });
        return entries;
    }
}
