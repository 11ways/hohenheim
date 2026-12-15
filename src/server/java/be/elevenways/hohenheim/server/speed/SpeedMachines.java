package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.bench.RunSummary;
import be.elevenways.zenit.bench.Comparison;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Every machine side by side (board FO178 screen 2): this server's own machines, those of the servers it manages as
 * each last told them (SpeedStates), and the computers whose result files an operator added by hand.
 *
 * AIDEV-NOTE: one row per MACHINE, never per server record (ServerMachines). The list's reads are flat whatever the
 * servers, machines and runs: the server records, their runs of six months (SpeedResults.of, one query), which were
 * measured before them (one grouped query), the facts of the newest measured run of each (one query), the links and
 * every managed server's told state (one query each), and the added computers' runs (one query, at most
 * SpeedComputers.MOST_COMPUTERS times MOST_RUNS rows). One row ({@link #of}) or one managed server's tab
 * ({@link #toldFor}) reads only its own origin: one machine's runs, one computer's, or one managed server's told
 * entries. A managed server is never asked here: what it told rides the link's regular sync, so a page that does not
 * show this view asks nothing and this one asks nobody. What is shown of a managed server is what SpeedKnown judges
 * of its link's state; every told value is taken by its kind and range (SpeedResults.runOfWire, factsOfWire), and a
 * told entry past {@link #TOLD_DOCUMENT} or a server past {@link #TOLD_MACHINES} entries is read no further. Every
 * score is read against THIS build's reference, so all rows stand on one scale. Localized content: names are
 * content; everything else here is numbers, facts and keys.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedMachines {

    /** Where a row's machine is measured. */
    public enum Origin {
        /** A machine of this server's own records. */
        OWN,
        /** A machine of a server this one manages, as that server told it. */
        MANAGED,
        /** A computer without Hohenheim whose result file an operator added by hand. */
        ADDED
    }

    /** The most machines one managed server's told state is read for; a server holds a few. */
    static final int TOLD_MACHINES = 64;

    /** The largest told entry read: its few shown runs' summaries and its facts are a few KiB. */
    static final int TOLD_DOCUMENT = 512 * 1024;

    /** The most told runs read of one machine: those a row beside the others reads (SpeedStates). */
    static final int TOLD_RUNS = Family.values().length + 1;

    /** The key prefix of a row per origin, and of a managed server's row that tells no machine. */
    private static final String OWN_KEY = "this-";
    private static final String HELD_KEY = "held-";
    private static final String ADDED_KEY = "added-";

    /**
     * One machine.
     *
     * @param key    its key among the rows
     * @param name   its name: the machine's, a computer's as given, or a managed server's when it told none
     * @param origin where it is measured
     * @param known  what is known of it here, and why
     * @param host   the key of the server record its Speed tab opens on here (an id, or a held record's list key),
     *               null for an added computer and a managed server that told no machine
     * @param speed  its runs, newest first, scored against this build's reference
     * @param facts  what it said about itself at its newest measured run, empty when none
     */
    public record Machine(@NonNull String key, @NonNull String name, @NonNull Origin origin,
                          SpeedKnown.@NonNull Knowledge known, @Nullable String host,
                          SpeedResults.@NonNull Speed speed, @NonNull Map<String, Object> facts) {

        /** @return the managed server it is told by, null for this server's own and an added computer */
        public @Nullable String server() {
            return this.known.server();
        }

        /**
         * @return its newest measured run as the program's comparison of two machines reads it: that run's stored
         *         summary and what the machine said about itself then, never its result file; null when none
         */
        public Comparison.@Nullable Kept kept() {
            List<SpeedResults.Run> measured = this.speed.measured();
            RunSummary summary = measured.isEmpty() ? null : measured.getFirst().summary();
            if (summary == null || summary.workloadSet() == null) {
                return null;
            }
            Map<Family, Comparison.KeptFamily> families = new EnumMap<>(Family.class);
            for (Family family : Family.values()) {
                RunSummary.FamilySummary planned = summary.family(family);
                if (planned != null) {
                    families.put(family, new Comparison.KeptFamily(planned.measured(), summary.state(family)));
                }
            }
            return new Comparison.Kept(summary.workloadSet(), this.facts, families);
        }

        /** @return when its newest measured run started, null when none in reach */
        public @Nullable Instant measuredAt() {
            List<SpeedResults.Run> measured = this.speed.measured();
            return measured.isEmpty() ? null : measured.getFirst().startedAt();
        }
    }

    /**
     * One machine of this server's own records.
     *
     * @param key     its machine key (ServerMachines.keyOf)
     * @param name    its name (ServerMachines.nameOf)
     * @param records its records, by id
     * @param speed   its runs
     */
    record OwnMachine(@NonNull String key, @NonNull String name, @NonNull List<Row> records,
                      SpeedResults.@NonNull Speed speed) {
    }

    private SpeedMachines() {
    }

    /**
     * @return every machine this server shows side by side: its own, then on a server that manages others theirs by
     *         server, then the computers added by hand; on a server with a master its own alone
     */
    public static @NonNull List<Machine> all() {
        List<Machine> machines = new ArrayList<>(ownAndAdded(own(), LinkedServers.hasMaster() ? Map.of()
            : SpeedResults.computers()));
        if (!LinkedServers.hasMaster()) {
            machines.addAll(managed(null));
        }
        machines.sort((a, b) -> Integer.compare(a.origin().ordinal(), b.origin().ordinal()));
        return machines;
    }

    /** @return the machine of that key, read from its own origin alone; null for none */
    public static @Nullable Machine of(@Nullable String key) {
        if (key == null) {
            return null;
        }
        List<Machine> found;
        if (key.startsWith(OWN_KEY)) {
            String machine = key.substring(OWN_KEY.length());
            Map<String, List<Row>> records = records();
            List<Row> its = records.get(machine);
            found = its == null ? List.of() : ownAndAdded(own(Map.of(machine, its)), Map.of());
        } else if (key.startsWith(ADDED_KEY)) {
            found = LinkedServers.hasMaster() ? List.of()
                : ownAndAdded(List.of(), SpeedResults.computer(key.substring(ADDED_KEY.length())));
        } else if (key.startsWith(HELD_KEY) && !LinkedServers.hasMaster()) {
            found = managed(peerOf(key.substring(HELD_KEY.length())));
        } else {
            found = List.of();
        }
        for (Machine machine : found) {
            if (machine.key().equals(key)) {
                return machine;
            }
        }
        return null;
    }

    /**
     * What this server knows of a managed server's machine whose Speed tab opens on a held server record.
     *
     * @param known   what is known of it, and why (the managed server's link state, what it told)
     * @param machine the machine as last told, null when it told none for that record
     */
    public record Held(SpeedKnown.@NonNull Knowledge known, @Nullable Machine machine) {
    }

    /**
     * @return what this server knows of the managed server's machine whose Speed tab opens on that held server record,
     *         read from that server's link and told entries alone; null for a key of no server this one manages
     */
    public static @Nullable Held heldFor(@NonNull String hostKey) {
        String peer = peerOf(hostKey);
        List<Machine> machines = peer == null ? List.of() : managed(peer);
        if (machines.isEmpty()) {
            return null;
        }
        for (Machine machine : machines) {
            if (hostKey.equals(machine.host())) {
                return new Held(machine.known(), machine);
            }
        }
        SpeedKnown.Knowledge any = machines.getFirst().known();
        // It tells machines, none of them this record's: for this record it told nothing.
        return new Held(any.known().showsNumbers() ? new SpeedKnown.Knowledge(SpeedKnown.ofLink(
            Objects.requireNonNull(any.link()), false, false), any.server(), any.link(), any.since(), null) : any, null);
    }

    /** @return the name of the computer an added row's key names, null for any other key */
    public static @Nullable String computerOf(@NonNull String key) {
        return key.startsWith(ADDED_KEY) ? key.substring(ADDED_KEY.length()) : null;
    }

    /** @return this server's own machines with their runs: the server records and their runs */
    static @NonNull List<OwnMachine> own() {
        return own(records());
    }

    /** @return this server's records by the machine they run on, each machine's by id: one query */
    static @NonNull Map<String, List<Row>> records() {
        List<Row> all = Models.get(HostModel.class).find().all();
        Map<String, List<Row>> byMachine = new LinkedHashMap<>();
        for (Row record : all) {
            String key = ServerMachines.keyOf(record);
            if (!byMachine.containsKey(key)) {
                byMachine.put(key, ServerMachines.recordsOf(record, all));
            }
        }
        return byMachine;
    }

    /** @return these machines with their names and runs: one query of their runs, one of those measured before */
    static @NonNull List<OwnMachine> own(@NonNull Map<String, List<Row>> byMachine) {
        if (byMachine.isEmpty()) {
            return List.of();
        }
        int controllerId = HostModel.localHostId();
        Map<String, SpeedResults.Speed> speeds = SpeedResults.of(byMachine.keySet());
        List<OwnMachine> machines = new ArrayList<>();
        byMachine.forEach((key, records) -> machines.add(new OwnMachine(key,
            ServerMachines.nameOf(records, controllerId), records, Objects.requireNonNull(speeds.get(key)))));
        return machines;
    }

    /**
     * @return the newest measured run, then for each family the newest run not established disturbed in it, each
     *         once: every run a row beside the others reads
     */
    static @NonNull List<SpeedResults.Run> shownRuns(SpeedResults.@NonNull Speed speed) {
        List<SpeedResults.Run> runs = new ArrayList<>(newestMeasured(speed));
        for (Family family : Family.values()) {
            SpeedResults.Shown clean = speed.clean(family);
            if (clean != null && !runs.contains(clean.run())) {
                runs.add(clean.run());
            }
        }
        return runs;
    }

    /** @return these own machines and computers as rows, with the facts of each one's newest run: one query */
    private static @NonNull List<Machine> ownAndAdded(@NonNull List<OwnMachine> own,
                                                      @NonNull Map<String, SpeedResults.Speed> computers) {
        List<SpeedResults.Run> newest = new ArrayList<>();
        for (OwnMachine machine : own) {
            newest.addAll(newestMeasured(machine.speed()));
        }
        for (SpeedResults.Speed computer : computers.values()) {
            newest.addAll(newestMeasured(computer));
        }
        Map<Integer, Map<String, Object>> facts = newest.isEmpty() ? Map.of() : SpeedResults.factsOf(newest);
        List<Machine> machines = new ArrayList<>();
        for (OwnMachine machine : own) {
            List<SpeedResults.Run> last = newestMeasured(machine.speed());
            machines.add(new Machine(OWN_KEY + machine.key(), machine.name(), Origin.OWN,
                SpeedKnown.Knowledge.OWN_RUNS, String.valueOf((Object) machine.records().getFirst().get(HostModel.ID)),
                machine.speed(), last.isEmpty() ? Map.of() : facts.getOrDefault(last.getFirst().id(), Map.of())));
        }
        computers.forEach((name, speed) -> {
            List<SpeedResults.Run> last = newestMeasured(speed);
            machines.add(new Machine(ADDED_KEY + name, name, Origin.ADDED, SpeedKnown.Knowledge.OWN_RUNS, null, speed,
                last.isEmpty() ? Map.of() : facts.getOrDefault(last.getFirst().id(), Map.of())));
        });
        return machines;
    }

    private static @NonNull List<SpeedResults.Run> newestMeasured(SpeedResults.@NonNull Speed speed) {
        List<SpeedResults.Run> measured = speed.measured();
        return measured.isEmpty() ? List.of() : List.of(measured.getFirst());
    }

    /** @return the linked server a held key starts with ({@code <peer>-...}) among those this one manages, or null */
    private static @Nullable String peerOf(@NonNull String key) {
        for (Row link : LinkedServers.all()) {
            String peer = ClusterRecords.peerKey(link);
            if (LinkedServers.roleOf(link) == LinkRole.MANAGES && (key.equals(peer) || key.startsWith(peer + "-"))) {
                return peer;
            }
        }
        return null;
    }

    /**
     * @param only the one managed server to read, null for every one
     * @return the machines of the servers this one manages, as each last told them and as its link's state judges
     *         that: the links and the told entries, one query each (two for one server)
     */
    private static @NonNull List<Machine> managed(@Nullable String only) {
        List<Row> links = new ArrayList<>();
        for (Row link : LinkedServers.all()) {
            if (LinkedServers.roleOf(link) == LinkRole.MANAGES
                    && (only == null || only.equals(ClusterRecords.peerKey(link)))) {
                links.add(link);
            }
        }
        if (links.isEmpty()) {
            return List.of();
        }
        Map<String, List<PeerRecords.KeptRecord>> told = only == null ? toldByEveryPeer() : toldBy(only);
        links.sort((a, b) -> String.valueOf((Object) a.get(LinkedServerModel.NAME))
            .compareToIgnoreCase(String.valueOf((Object) b.get(LinkedServerModel.NAME))));
        List<Machine> machines = new ArrayList<>();
        for (Row link : links) {
            String peer = ClusterRecords.peerKey(link);
            String server = String.valueOf((Object) link.get(LinkedServerModel.NAME));
            LinkState state = LinkState.of(link);
            List<PeerRecords.KeptRecord> records = told.getOrDefault(peer, List.of());
            SpeedKnown known = SpeedKnown.ofLink(state, !records.isEmpty(), notTold(link));
            if (records.isEmpty() || !known.showsNumbers()) {
                machines.add(new Machine(HELD_KEY + peer, server, Origin.MANAGED, new SpeedKnown.Knowledge(known,
                    server, state, LinkState.silentSince(link), null), null, SpeedResults.speedOf(List.of(), false),
                    Map.of()));
                continue;
            }
            for (PeerRecords.KeptRecord record : records) {
                machines.add(toldMachine(peer, new SpeedKnown.Knowledge(known, server, state,
                    LinkState.silentSince(link), record.lastChanged()), record));
            }
        }
        return machines;
    }

    /** @return every managed server's told entries by server, at most {@link #TOLD_MACHINES} each: one query */
    private static @NonNull Map<String, List<PeerRecords.KeptRecord>> toldByEveryPeer() {
        Map<String, List<PeerRecords.KeptRecord>> told = new LinkedHashMap<>();
        for (PeerRecords.PeerKept kept : PeerRecords.everyPeer(SpeedStates.KIND)) {
            List<PeerRecords.KeptRecord> its = told.computeIfAbsent(kept.peer(), any -> new ArrayList<>());
            if (its.size() < TOLD_MACHINES) {
                its.add(kept.record());
            }
        }
        return told;
    }

    /** @return one managed server's told entries, at most {@link #TOLD_MACHINES}: two queries */
    private static @NonNull Map<String, List<PeerRecords.KeptRecord>> toldBy(@NonNull String peer) {
        List<String> keys = new ArrayList<>();
        for (PeerRecords.KeptEntry entry : PeerRecords.page(peer, SpeedStates.KIND, null, TOLD_MACHINES).entries()) {
            keys.add(entry.key());
        }
        if (keys.isEmpty()) {
            return Map.of();
        }
        Collection<PeerRecords.KeptRecord> kept = PeerRecords.read(SpeedStates.KIND, Map.of(peer, keys))
            .getOrDefault(peer, Map.of()).values();
        return Map.of(peer, List.copyOf(kept));
    }

    /** @return whether the last sync of a link found that its server tells no speed: a build before it */
    private static boolean notTold(@NonNull Row link) {
        String skipped = link.get(LinkedServerModel.SKIPPED);
        if (skipped == null) {
            return false;
        }
        for (String kind : skipped.split(",")) {
            if (SpeedStates.KIND.toString().equals(kind.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return a machine as its managed server told it (SpeedStates), every value taken by its kind and range; a
     *         document this build cannot read is a row saying so, never left out
     */
    private static @NonNull Machine toldMachine(@NonNull String peer, SpeedKnown.@NonNull Knowledge known,
                                                PeerRecords.@NonNull KeptRecord record) {
        Object parsed;
        try {
            parsed = record.document().length() > TOLD_DOCUMENT ? null : Zenit.DRY.parseJsonTree(record.document());
        } catch (RuntimeException unreadable) {
            parsed = null;
        }
        String key = HELD_KEY + peer + "-" + record.key();
        String name = record.title().length() > SpeedResults.WIRE_TEXT ? record.key() : record.title();
        if (!(parsed instanceof Map<?, ?> document)) {
            Blast.log("SPEED: a machine", known.server(), "told does not read");
            return new Machine(key, name, Origin.MANAGED, new SpeedKnown.Knowledge(SpeedKnown.UNREADABLE,
                known.server(), known.link(), known.since(), known.toldAt()), null,
                SpeedResults.speedOf(List.of(), false), Map.of());
        }
        List<SpeedResults.Run> runs = new ArrayList<>();
        if (document.get(SpeedStates.RUNS) instanceof Collection<?> wire) {
            for (Object each : wire) {
                SpeedResults.Run run = each instanceof Map<?, ?> map ? SpeedResults.runOfWire(map) : null;
                if (run != null && runs.size() < TOLD_RUNS) {
                    runs.add(run);
                }
            }
        }
        runs.sort((a, b) -> b.startedAt().compareTo(a.startedAt()));
        Object host = document.get(SpeedStates.HOST);
        boolean hostKnown = host instanceof Number id && id.doubleValue() == Math.rint(id.doubleValue())
            && id.doubleValue() > 0 && id.doubleValue() <= Integer.MAX_VALUE;
        return new Machine(key, name, Origin.MANAGED, known, hostKnown ? peer + "-" + ((Number) host).intValue() : null,
            SpeedResults.speedOf(runs, Boolean.TRUE.equals(document.get(SpeedStates.BEFORE))),
            SpeedResults.factsOfWire(document.get(SpeedStates.FACTS)));
    }
}
