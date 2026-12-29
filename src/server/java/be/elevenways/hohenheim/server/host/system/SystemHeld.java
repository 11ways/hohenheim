package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A server's updates as its System tab reads them, on the server itself and on a master managing it: its state, its
 * installs, every installed package, and what an install would do.
 *
 * AIDEV-NOTE: what crosses the link is what the machine's helper said, in pieces of {@link #PIECE} characters, so the
 * asking install reads it with its own build. One page carries it whole or it is refused in words: half a reading would
 * claim what nobody read, and a second page would ask the machine anew. Localized content: none, the rows are the
 * machine's words, facts and keys.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemHeld {

    /** The read; {@link #PART} says which part. */
    public static final Identifier READ = HohenheimIds.id("server_system");

    static final String PART = "part";
    static final String STATE = "state";
    static final String INSTALLED = "installed";
    static final String REHEARSE = "rehearse";
    static final String CHOICE = "choice";
    static final String PACKAGE = "package";

    private static final String KIND = "kind";
    private static final String TEXT = "text";
    private static final String PIECE_KIND = "piece";
    private static final int PIECE = 10_000;

    /** The installs one read answers. */
    static final int RUNS = 9;

    /**
     * One install, a repair or a skipped night, as the tab lists it.
     *
     * @param operationRun the operation run whose press started it, known only on the install that keeps it: it never
     *                     crosses the link, where that number would name another run
     */
    public record Run(int id, @NonNull String trigger, @NonNull String choice, @NonNull List<String> packages,
                      @Nullable String askedBy, @Nullable Instant startedAt, @Nullable Instant endedAt,
                      @NonNull SystemOutcome outcome, @Nullable String reason, @NonNull SystemStory story,
                      @Nullable Long operationRun) {

        private @NonNull Run pressedBy(@Nullable Long run) {
            return new Run(this.id, this.trigger, this.choice, this.packages, this.askedBy, this.startedAt,
                this.endedAt, this.outcome, this.reason, this.story, run);
        }
    }

    /**
     * Everything the System tab draws.
     *
     * @param nightly   whether its security updates go in every night
     * @param nightlyAt when, by the office clock of the install that keeps it
     * @param readAt    when it last said its state, null while never
     * @param triedAt   when it was last asked
     * @param trouble   why the last ask came to nothing (SystemWords.reason says it), null when it answered
     * @param state     what it said, null while it was never read
     * @param runs      its newest installs, newest first; a running one is the first
     * @param rereading whether it started after it said that, and is being read again
     * @param restarting when the restart under way was ordered, null when none is
     * @param stays     its services that run now and that no start brings back, null when not known
     * @param failed    its units that failed at its last start and did not before it
     */
    public record View(boolean nightly, @NonNull LocalTime nightlyAt, @Nullable Instant readAt,
                       @Nullable Instant triedAt, @Nullable String trouble, @Nullable SystemState state,
                       @NonNull List<Run> runs, boolean rereading, @Nullable Instant restarting,
                       @Nullable List<MachineServices.Stays> stays, @NonNull List<String> failed) {
    }

    private SystemHeld() {
    }

    /** Declares the read; called at the MODULES boot stage. */
    public static void init() {
        CarriedReads.declare(READ, HostModel.class, SystemHeld::read);
    }

    /** @return the System tab of a server this install keeps */
    public static @NonNull View of(@NonNull Row server) {
        String machine = ServerMachines.keyOf(server);
        return of(ServerMachines.recordsOf(server), SystemUpdates.stored(machine), SystemUpdates.runsOf(machine, RUNS));
    }

    /** @return the same from what its caller read: every record of the machine, its reading and its installs */
    public static @NonNull View of(@NonNull List<Row> records, @Nullable Row stored, @NonNull List<Row> runs) {
        View view = view(rowsOf(records, stored, runs));
        Map<Integer, Long> pressed = new HashMap<>();
        runs.forEach(run -> pressed.put(run.get(SystemUpdateRunModel.ID), run.get(SystemUpdateRunModel.OPERATION_RUN)));
        return new View(view.nightly(), view.nightlyAt(), view.readAt(), view.triedAt(), view.trouble(), view.state(),
            view.runs().stream().map(run -> run.pressedBy(pressed.get(run.id()))).toList(), view.rereading(),
            view.restarting(), view.stays(), view.failed());
    }

    /**
     * @return the System tab of a server a managed install keeps, read there now
     * @throws DomainRefusal when it did not answer, or its build does not know the read
     */
    public static @NonNull View of(@NonNull KeptRow server, @NonNull AccessContext caller) {
        return view(page(server, Map.of(PART, STATE), caller));
    }

    /** @return every package installed on a managed install's server, read there now */
    public static @NonNull List<SystemState.Installed> installed(@NonNull KeptRow server,
                                                                 @NonNull AccessContext caller) {
        return PackageManagers.APT.installed(joined(page(server, Map.of(PART, INSTALLED), caller)));
    }

    /** @return what an install on a managed install's server would do, rehearsed there now */
    public static @NonNull SystemRehearsal rehearsal(@NonNull KeptRow server, SystemUpdates.@NonNull Choice choice,
                                                     @Nullable String name, @NonNull AccessContext caller) {
        return PackageManagers.APT.rehearsal(joined(page(server, Map.of(PART, REHEARSE, CHOICE, choice.key(),
            PACKAGE, name == null ? "" : name), caller)));
    }

    private static @NonNull List<Map<String, Object>> page(@NonNull KeptRow server, @NonNull Map<String, String> asked,
                                                           @NonNull AccessContext caller) {
        return CarriedReads.page(READ, server, asked, null, CarriedReads.MOST, caller).rows();
    }

    /** @throws DomainRefusal {@code PERMISSION_DENIED} for anyone but an operator */
    private static CarriedReads.@NonNull Page read(@NonNull Row server, @NonNull Map<String, String> asked,
                                                   @Nullable String after, int limit, @NonNull AccessContext person) {
        if (!person.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        try {
            List<Map<String, Object>> rows = switch (asked.getOrDefault(PART, STATE)) {
                case INSTALLED -> pieces(SystemUpdates.installedSaid(server));
                case REHEARSE -> pieces(SystemUpdates.rehearsalSaid(server,
                    SystemUpdates.Choice.ofKey(asked.get(CHOICE)), asked.get(PACKAGE)));
                default -> {
                    String machine = ServerMachines.keyOf(server);
                    yield rowsOf(ServerMachines.recordsOf(server), SystemUpdates.stored(machine),
                        SystemUpdates.runsOf(machine, RUNS));
                }
            };
            if (rows.size() > limit) {
                throw Violations.ofForm(SystemUpdates.words("too_long"));
            }
            return new CarriedReads.Page(rows, null);
        } catch (SystemUpdates.NotAnswered silent) {
            throw Violations.ofForm(SystemWords.reason(String.valueOf(silent.getMessage())));
        }
    }

    private static @NonNull List<Map<String, Object>> rowsOf(@NonNull List<Row> records, @Nullable Row stored,
                                                             @NonNull List<Row> runs) {
        Map<String, Object> system = new LinkedHashMap<>();
        system.put(KIND, "system");
        system.put("nightly", SystemUpdates.nightly(records));
        system.put("nightlyAt", SystemUpdates.nightlyAt(records).toString());
        system.put("readAt", seconds(stored == null ? null : stored.get(ServerSystemModel.READ_AT)));
        system.put("triedAt", seconds(stored == null ? null : stored.get(ServerSystemModel.TRIED_AT)));
        Row through = ServerMachines.shellRecord(records);
        system.put("trouble", through != null && PrivilegedHelperCheck.runsNone(through) ? SystemUpdates.NOT_OURS
            : stored == null ? null : stored.get(ServerSystemModel.TROUBLE));
        system.put("rereading", SystemStarts.stale(stored));
        system.put("restarting", seconds(SystemStarts.restartingSince(stored)));
        system.put("stays", stored == null ? null : stored.get(ServerSystemModel.SERVICES));
        system.put("failed", stored == null ? null : stored.get(ServerSystemModel.FAILED_SINCE));
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(system);
        for (Row run : runs) {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put(KIND, "run");
            wire.put("id", run.get(SystemUpdateRunModel.ID));
            wire.put("trigger", run.get(SystemUpdateRunModel.TRIGGER));
            wire.put("choice", run.get(SystemUpdateRunModel.CHOICE));
            wire.put("packages", run.get(SystemUpdateRunModel.PACKAGES));
            wire.put("askedBy", run.get(SystemUpdateRunModel.ASKED_BY));
            wire.put("startedAt", seconds(run.get(SystemUpdateRunModel.STARTED_AT)));
            wire.put("endedAt", seconds(run.get(SystemUpdateRunModel.ENDED_AT)));
            wire.put("outcome", run.get(SystemUpdateRunModel.OUTCOME));
            wire.put("reason", run.get(SystemUpdateRunModel.REASON));
            wire.put("story", run.get(SystemUpdateRunModel.STORY));
            rows.add(wire);
        }
        if (stored != null && stored.get(ServerSystemModel.SAID) != null) {
            rows.addAll(pieces(stored.get(ServerSystemModel.SAID)));
        }
        return rows;
    }

    private static @NonNull View view(@NonNull List<Map<String, Object>> rows) {
        Map<String, Object> system = Map.of();
        List<Run> runs = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if ("system".equals(row.get(KIND))) {
                system = row;
            } else if ("run".equals(row.get(KIND))) {
                String story = text(row.get("story"));
                String packages = text(row.get("packages"));
                runs.add(new Run(RawValues.intOr(row.get("id"), 0), RawValues.trimmed(row.get("trigger")),
                    RawValues.trimmed(row.get("choice")),
                    packages == null || packages.isEmpty() ? List.of() : List.of(packages.split("\n")),
                    text(row.get("askedBy")), instant(row.get("startedAt")), instant(row.get("endedAt")),
                    SystemOutcome.ofKey(text(row.get("outcome"))), text(row.get("reason")),
                    SystemStory.of(story == null ? List.of() : List.of(story.split("\n"))), null));
            }
        }
        String said = joined(rows);
        String at = text(system.get("nightlyAt"));
        return new View(!Boolean.FALSE.equals(system.get("nightly")),
            at != null && at.matches("([01]\\d|2[0-3]):[0-5]\\d") ? LocalTime.parse(at) : SystemUpdates.USUAL,
            instant(system.get("readAt")), instant(system.get("triedAt")), text(system.get("trouble")),
            said.isEmpty() ? null : PackageManagers.read(said), List.copyOf(runs),
            Boolean.TRUE.equals(system.get("rereading")), instant(system.get("restarting")),
            MachineServices.ofWire(text(system.get("stays"))), MachineServices.lines(text(system.get("failed"))));
    }

    private static @NonNull List<Map<String, Object>> pieces(@NonNull String said) {
        List<Map<String, Object>> pieces = new ArrayList<>();
        for (int from = 0; from < said.length(); from += PIECE) {
            Map<String, Object> piece = new LinkedHashMap<>();
            piece.put(KIND, PIECE_KIND);
            piece.put(TEXT, said.substring(from, Math.min(said.length(), from + PIECE)));
            pieces.add(piece);
        }
        return pieces;
    }

    private static @NonNull String joined(@NonNull List<Map<String, Object>> rows) {
        StringBuilder said = new StringBuilder();
        for (Map<String, Object> row : rows) {
            if (PIECE_KIND.equals(row.get(KIND)) && row.get(TEXT) instanceof String text) {
                said.append(text);
            }
        }
        return said.toString();
    }

    /** @return the shapes of this read's rows as they cross the link, for the link protocol's pin */
    public static @NonNull List<String> shapes() {
        return List.of("carried read " + READ + " parts " + String.join(" ", STATE, INSTALLED, REHEARSE),
            "carried read " + READ + " kind=system failed nightly nightlyAt readAt rereading restarting stays"
                + " trouble triedAt",
            "carried read " + READ + " kind=run askedBy choice endedAt id outcome packages reason startedAt story"
                + " trigger",
            "carried read " + READ + " kind=" + PIECE_KIND + " " + TEXT);
    }

    private static @Nullable Long seconds(@Nullable Instant at) {
        return at == null ? null : at.getEpochSecond();
    }

    private static @Nullable Instant instant(@Nullable Object seconds) {
        Long at = RawValues.parsedLong(seconds);
        return at == null ? null : Instant.ofEpochSecond(at);
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text ? text : null;
    }
}
