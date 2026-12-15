package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The state kind of speed: what this server tells its master of how fast each of its machines is, so the master's
 * side-by-side view (SpeedMachines) shows it without asking, and keeps it with its date while this server is silent.
 *
 * AIDEV-NOTE: one entry per MACHINE of this server (SpeedMachines.own), keyed by its machine key: its name, the record
 * its Speed tab opens on, the runs a row beside the others reads (the newest measured one and, per number, the newest
 * one not established disturbed) as SpeedResults.wireOf spells them, each with its stored summary, and what the
 * machine said about itself at its newest measured run, which with that run's summary is all the program's
 * comparison of two machines reads (Comparison.Kept): never the result file (about 46 KiB), so an entry is a few KiB.
 * The master scores the runs against its OWN reference. Asked at every generations call of the master (each minute),
 * the entries are read again only after a run or a weekly time changed in this process (SpeedRuns.changes) or the
 * server records' stored generation moved (one primary-key read, StoredGenerations): a quiet install reads that one
 * row a minute; while the host probe stamps its records (each minute) they are read again too, a few rows, as the
 * master's own sync of the hosts kind reads them whole after each such stamp. An entry crosses the link only when it
 * differs from the last read (SharedStates' generation). Declared over speed_runs' schema: its summaries are that
 * table's values, judged as its fields when told. Localized content: none, the names are content and the rest
 * numbers, facts and keys.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedStates {

    /** The kind the machines' speed is offered and kept under. */
    public static final Identifier KIND = HohenheimIds.id("speed_state");

    /** An entry's facts, by name. */
    static final String HOST = "host";
    static final String RUNS = "runs";
    static final String BEFORE = "measuredBefore";
    static final String FACTS = "facts";

    /** The entries last read, under what they were read at. */
    private static volatile @Nullable Read last;

    private record Read(long changes, long records, @NonNull List<SharedRow> entries) {
    }

    private SpeedStates() {
    }

    /** Offers this server's machines' speed to its master, once however often the cluster handlers install. */
    public static void declare() {
        if (!SharedStates.declares(KIND)) {
            SharedStates.declare(KIND, SpeedStates.class, SpeedRunModel.SCHEMA, SpeedStates::entries);
        }
    }

    /** @return this server's machines as its master keeps them: one entry per machine, its name as the title */
    private static @NonNull List<SharedRow> entries() {
        long changes = SpeedRuns.changes();
        Model hosts = Models.get(HostModel.class);
        Datasource datasource = hosts.getResolvedDatasource();
        long records = datasource.hasActiveTransaction() ? -1 : StoredGenerations.current(hosts, datasource);
        Read known = last;
        if (known != null && records >= 0 && known.changes() == changes && known.records() == records) {
            return known.entries();
        }
        List<SpeedMachines.OwnMachine> own = SpeedMachines.own(SpeedMachines.records());
        List<SpeedResults.Run> newest = new ArrayList<>();
        for (SpeedMachines.OwnMachine machine : own) {
            List<SpeedResults.Run> measured = machine.speed().measured();
            if (!measured.isEmpty()) {
                newest.add(measured.getFirst());
            }
        }
        Map<Integer, Map<String, Object>> facts = SpeedResults.factsOf(newest);
        List<SharedRow> entries = new ArrayList<>();
        for (SpeedMachines.OwnMachine machine : own) {
            Map<String, Object> document = new LinkedHashMap<>();
            document.put(HOST, machine.records().getFirst().get(HostModel.ID));
            List<Map<String, Object>> runs = new ArrayList<>();
            for (SpeedResults.Run run : SpeedMachines.shownRuns(machine.speed())) {
                runs.add(SpeedResults.wireOf(run));
            }
            document.put(RUNS, runs);
            document.put(BEFORE, machine.speed().measuredBefore());
            List<SpeedResults.Run> measured = machine.speed().measured();
            SpeedResults.Run newestRun = measured.isEmpty() ? null : measured.getFirst();
            document.put(FACTS, newestRun == null ? Map.of() : facts.getOrDefault(newestRun.id(), Map.of()));
            entries.add(new SharedRow(machine.key(), null, machine.name(), Zenit.DRY.toJson(document)));
        }
        List<SharedRow> read = List.copyOf(entries);
        last = new Read(changes, records, read);
        return read;
    }

    /** @return the shape of an entry's document as it crosses the link, for the link protocol's pin */
    public static @NonNull List<String> shapes() {
        return List.of("state kind " + KIND + " " + String.join(" ", List.of(BEFORE, FACTS, HOST, RUNS).stream()
            .sorted().toList()) + "; each run as carried read " + SpeedHeld.READ + " " + SpeedHeld.KIND + "="
            + SpeedHeld.RUN);
    }
}
