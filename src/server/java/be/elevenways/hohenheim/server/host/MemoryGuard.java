package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * A machine's memory guard: its own services keep a part of the memory, and one process of the app farthest above its
 * reservation is ended when the whole machine stands still for memory, both by the privileged helper's memory-guard
 * arm; here it is told which apps there are and what each reserved, and what it did is told on.
 *
 * AIDEV-NOTE: the guard decides and acts alone, on the machine, while everything else hangs: nothing here takes part.
 * Every minute the arm says what happened since the last event told; the mark moves past an event only once its app's
 * history, the server's and the alert hold it, so a busy database delays the telling and never loses it (a crash
 * between the two may tell one twice).
 *
 * AIDEV-NOTE: ON for every machine unless a person switched it off (CHOSEN_KEY); one state per MACHINE, on the record
 * it is driven through, as ProcessorBoost's. An app is listed by what it reserves (InstanceCapacity#reservedMbOf);
 * what is not listed (a container of somebody else, a database server Hohenheim books nothing for) is never touched.
 *
 * AIDEV-NOTE: a guard that should run and cannot needs attention (UsageTrouble.Rule#MEMORY_GUARD, judged on
 * {@link State#troubled}): at once where the machine refused it, and once it was found resting for
 * {@link #RESTS_FOR}, as one minute without it (its own restart) mends itself. A helper too old for it is said where
 * helpers are (HostAttention#helpersBehind).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MemoryGuard {

    /** The capabilities key of a machine's guard, on the record it is driven through. */
    static final String KEY = "memory_guard";

    /** The capabilities key of the choice, who made it and when, on the same record. */
    static final String CHOSEN_KEY = "memory_guard_chosen";

    /** server_set's argument: {@link #ON} or {@link #OFF}. */
    public static final String GUARD = "memory_guard";

    /** server_set's entry for {@link #GUARD}. */
    public static final FormEntry GUARD_ENTRY = Plain.of(StringField.builder(GUARD)
        .help(HohenheimMicrocopy.HELP.of("server_memory_guard")).build());

    /** The read line this says. */
    public static final String READ_GUARD = "memory_guard";

    public static final String ON = "on";
    public static final String OFF = "off";

    /** How the arm starts the line of an event, its values after it, each behind a tab. */
    public static final String EVENT = "event";

    /** The arm's line for a guard that runs. */
    public static final String RUNS_LINE = "guard on";

    /** The arm's line for a guard that does not. */
    public static final String RESTS_LINE = "guard off";

    /** The arm's line for a machine that is a container itself: no guard is started there. */
    public static final String CONTAINED_LINE = "guard contained";

    /** The outcome of a process seen gone; every other but {@link #NOBODY} says it was not established. */
    public static final String ENDED = "ended";

    /** The outcome where no app held more than it reserved, so nothing was ended. */
    public static final String NOBODY = "none";

    /** How long a refused machine waits before it is told again, and how often a guard told already is told again. */
    public static final Duration RETRY = Duration.ofMinutes(15);
    static final Duration LOOK = Duration.ofHours(1);

    /** How long a guard told to run is found resting before it is said. */
    static final Duration RESTS_FOR = Duration.ofMinutes(5);

    private static final long ASK_SECONDS = 60;
    private static final int KEPT_EVENTS = 5;
    private static final int EVENT_VALUES = 14;

    /** How the helper starts a refusal. */
    private static final String REFUSED = "hohenheim-helper: refused: ";

    private static final PrivilegedHelper.Verb VERB = PrivilegedHelper.Verb.MEMORY_GUARD;

    /**
     * One time the machine stood still, as the guard wrote it.
     *
     * @param outcome what became of it: {@link #ENDED}, {@link #NOBODY}, or not established
     * @param app     the app's key ({@link #listOf}), "-" for none
     * @param held    what the app held in bytes, and what it reserved
     * @param still   the share of the seconds before in which all work stood still
     */
    public record Event(long at, @NonNull String outcome, @NonNull String app, @NonNull String process,
                        long processBytes, long held, long reserved, double still, long total, long available) {

        /** @return the event of an arm's line, null for a line that is none */
        static @Nullable Event ofLine(@NonNull String line) {
            String[] values = line.split("\t", -1);
            if (values.length != EVENT_VALUES || !values[0].equals(EVENT)) {
                return null;
            }
            try {
                return new Event(Long.parseLong(values[1]), values[2], values[3], values[5],
                    Long.parseLong(values[6]), Long.parseLong(values[7]), Long.parseLong(values[8]),
                    Double.parseDouble(values[9]), Long.parseLong(values[10]), Long.parseLong(values[11]));
            } catch (NumberFormatException unreadable) {
                return null;
            }
        }
    }

    /**
     * A machine's guard as it last answered.
     *
     * @param runs    whether the guard runs, null for never established
     * @param list    the mark of the list and the switch last told
     * @param told    the moment of the last event told, in epoch seconds
     * @param last    the last events in words with their moment, newest first
     * @param refusal why it was refused, in the helper's words, null where it was not
     * @param wrote   when the list was last told
     * @param since   since when it should run and does not, null while it does or need not
     * @param contained whether the machine is a container itself, whose memory the server it runs on looks after
     */
    public record State(@Nullable Boolean runs, @NonNull String list, long told, @NonNull List<String> last,
                        @Nullable String refusal, @NonNull Instant wrote, @Nullable Instant since,
                        boolean contained) {

        public State {
            last = List.copyOf(last);
        }

        /** @return whether a guard that should run cannot, as established at {@code at} */
        public boolean troubled(@NonNull Instant at) {
            return this.since != null && (this.refusal != null || !at.isBefore(this.since.plus(RESTS_FOR)));
        }
    }

    /** What was chosen for a machine, by whom and when; on by nobody where nothing was. */
    public record Chosen(boolean on, @Nullable String by, @Nullable Instant at) {
    }

    private MemoryGuard() {
    }

    // -- the minute --------------------------------------------------------------------------------------------------

    /** Settles a machine's minute on the record given (not saved), only where its machine is driven through it. */
    public static void settle(@NonNull Row server, @NonNull Instant at) {
        if (!watches(server)) {
            return;
        }
        State before = stateOf(server);
        boolean on = chosenOf(server).on();
        String apps = listOf(server);
        String list = (on ? ON : OFF) + Integer.toHexString(apps.hashCode());
        boolean write = before == null || !before.list().equals(list)
            || HelperRefusals.outgrown(server, VERB, before.refusal())
            || !at.isBefore(before.wrote().plus(before.refusal() == null ? LOOK : RETRY));
        if (!write && (before.refusal() != null || before.contained())) {
            return;
        }
        // The first ask tells nothing of before it: a guard left behind by another Hohenheim told its own.
        long mark = before == null ? at.getEpochSecond() : before.told();
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = write
            ? shell.runGiving(PrivilegedHelper.throughHelper(shell, VERB, "write", on ? ON : OFF, String.valueOf(mark)),
                apps, ASK_SECONDS)
            : shell.run(PrivilegedHelper.throughHelper(shell, VERB, "state", String.valueOf(mark)), ASK_SECONDS);
        Instant wrote = write ? at : before.wrote();
        String text = result.text();
        HelperRefusals.heard(server, VERB, result.ok() ? null : text);
        if (!result.ok()) {
            String said = PrivilegedHelper.saidBy(text);
            Blast.log("MEMORY GUARD:", server.get(HostModel.NAME), "-", said);
            boolean old = PrivilegedHelper.lacks(text);
            if (!old && !text.contains(REFUSED)) {
                return;
            }
            // An older helper is said where helpers are (HostAttention#helpersBehind) and establishes nothing of the
            // guard; refused while it need not run, nothing is wrong with it.
            Instant since = !on ? null : before != null && before.since() != null ? before.since() : old ? null : at;
            keep(server, new State(before == null ? null : before.runs(), list, mark, before == null ? List.of()
                : before.last(), said.isBlank() ? "-" : said.replaceFirst("\\.$", ""), wrote, since,
                false), at);
            return;
        }
        if (text.lines().anyMatch(line -> line.trim().equals(CONTAINED_LINE))) {
            keep(server, new State(false, list, mark, before == null ? List.of() : before.last(), null, wrote, null,
                true), at);
            return;
        }
        Boolean runs = null;
        List<String> last = new ArrayList<>(before == null ? List.of() : before.last());
        for (String line : text.split("\n")) {
            if (line.trim().equals(RUNS_LINE) || line.trim().equals(RESTS_LINE)) {
                runs = line.trim().equals(RUNS_LINE);
            }
            Event event = Event.ofLine(line);
            if (event == null) {
                continue;
            }
            try {
                last.addFirst(tell(server, event));
            } catch (RuntimeException untold) {
                Blast.log("MEMORY GUARD: could not tell yet what happened on", server.get(HostModel.NAME), "-", untold);
                break;
            }
            mark = event.at();
        }
        if (runs == null) {
            return;
        }
        // A guard found resting while it should run is told again in the next minute.
        String told = runs == on ? list : "";
        Instant since = !on || runs ? null : before != null && before.since() != null ? before.since() : at;
        keep(server, new State(runs, told, mark, last.subList(0, Math.min(KEPT_EVENTS, last.size())), null, wrote,
            since, false), at);
    }

    /**
     * @return whether the server's machine is driven through this record and lets it run the helper; one that does not
     *         has no guard of this Hohenheim, whoever else looks after it
     */
    static boolean watches(@NonNull Row server) {
        return SshPenalties.drives(server) && !PrivilegedHelperCheck.runsNone(server);
    }

    /**
     * Tells one event in the app's history, the server's and an alert, in one transaction: all of it or none.
     *
     * @return its words as they are stored
     */
    private static @NonNull String tell(@NonNull Row server, @NonNull Event event) {
        InstanceModel instances = Models.get(InstanceModel.class);
        Row app = event.app().matches("\\d+") ? instances.findById(Integer.valueOf(event.app())) : null;
        // An application's release is told under the application, which is what a person knows.
        Row owner = app == null ? null : instances.findById(ApplicationReleases.linkOwnerOf(app));
        Row shown = owner == null ? app : owner;
        String appName = shown == null ? event.app() : shown.get(InstanceModel.NAME);
        Microcopy words = HohenheimMicrocopy.SERVER_OVERVIEW.of(switch (event.outcome()) {
            case ENDED -> "memory_guard_ended";
            case NOBODY -> "memory_guard_nobody";
            default -> "memory_guard_unsure";
        }).withArg("app", appName).withArg("process", event.process()).withArg("size", event.processBytes())
            .withArg("held", event.held()).withArg("reserved", event.reserved())
            .withArg("still", Percent.of(Math.round(event.still() * 100))).withArg("total", event.total())
            .withArg("available", event.available()).withArg("at", Instant.ofEpochSecond(event.at()));
        String stored = ConsoleRedaction.storedLine(words, shown == null ? ConsoleRedaction.Secrets.NONE
            : ConsoleRedaction.secretsOf(shown.get(InstanceModel.ID)), DeployFailure.UNKNOWN.said(Map.of()));
        Blast.log("MEMORY GUARD:", server.get(HostModel.NAME), "stood still for memory:", event);
        instances.getResolvedDatasource().inTransaction(() -> {
            Change change = Change.fact(HohenheimActivityAction.MEMORY_GUARD_ACTED,
                Map.of(HohenheimActivityAction.REASON_KEY, stored));
            if (shown != null) {
                History.event(instances, shown.get(InstanceModel.ID), change);
            }
            History.event(Models.get(HostModel.class), server.get(HostModel.ID), change);
            Alerts.send(NotificationEvents.MEMORY_GUARD_ACTED, aboutOf(server),
                HohenheimMicrocopy.ALERT.of("memory_guard_acted_subject").withArg("name", nameOf(server)), words);
            return null;
        });
        return stored;
    }

    /** @return the machine's apps as the arm takes them, one a line in a steady order; a record without memory in none */
    static @NonNull String listOf(@NonNull Row server) {
        TreeSet<String> lines = new TreeSet<>();
        for (Row record : ServerMachines.recordsOf(server)) {
            for (Row app : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.HOST_ID.eq(record.get(HostModel.ID))).all()) {
                if (InstanceCapacity.maximumMbOf(app) <= 0) {
                    continue;
                }
                int id = app.get(InstanceModel.ID);
                String kind = InstanceKinds.handlerOf(app) instanceof VmKind ? "vm"
                    : HostModel.isIncus(record) ? "incus" : "docker";
                lines.add(String.join("\t", "app", String.valueOf(id), kind, ControllerScope.handle("instance", id),
                    String.valueOf(InstanceCapacity.reservedMbOf(app) * 1024 * 1024)));
            }
        }
        return lines.isEmpty() ? "" : String.join("\n", lines) + "\n";
    }

    // -- the switch --------------------------------------------------------------------------------------------------

    /**
     * server_set's {@code memory_guard}: judged before anything is written; the machine is told in this call.
     *
     * @throws Violations naming {@link #GUARD} for a word that is neither on nor off, or a helper too old for it
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        String asked = String.valueOf(text).trim();
        if (!asked.equals(ON) && !asked.equals(OFF)) {
            throw Violations.ofField(GUARD, text, HohenheimMicrocopy.VIOLATIONS.of("memory_guard_unknown")
                .withArg("value", asked));
        }
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        Microcopy refused = through == null ? null : PrivilegedHelperCheck.verbRefusal(through, VERB);
        if (refused != null) {
            throw Violations.ofField(GUARD, text, refused);
        }
        return () -> switchTo(server, asked.equals(ON));
    }

    /** Stores the choice with who made it on the record the machine is driven through, and tells the machine now. */
    public static void switchTo(@NonNull Row server, boolean on) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (through == null) {
            return;
        }
        Instant at = Now.instant();
        ServerRecords.change(through.get(HostModel.ID), stored ->
            HostPreflight.recordKeyed(stored, Map.of(CHOSEN_KEY, HeldSetting.chosen(on ? ON : OFF, at)), at));
        ServerRecords.Pass pass = ServerRecords.Pass.over(through.get(HostModel.ID));
        if (pass != null) {
            settle(pass.copy(), at);
            ServerRecords.change(through.get(HostModel.ID), stored -> pass.putOn(stored, at));
        }
    }

    /** @return what was chosen for the record's machine; on for nothing, or a choice this build does not know */
    public static @NonNull Chosen chosenOf(@NonNull Row record) {
        if (!(HostPreflight.storedMap(record, null).get(CHOSEN_KEY) instanceof Map<?, ?> stored)) {
            return new Chosen(true, null, null);
        }
        return new Chosen(!OFF.equals(stored.get("choice")), HeldSetting.by(stored),
            HeldSetting.instant(stored.get("at")));
    }

    // -- what is stored and read -------------------------------------------------------------------------------------

    /** @return the state kept on a record, null where none is (another record of the machine keeps it) */
    public static @Nullable State stateOf(@NonNull Row record) {
        if (!(HostPreflight.storedMap(record, null).get(KEY) instanceof Map<?, ?> stored)
                || !(stored.get("told") instanceof Number told)) {
            return null;
        }
        Instant wrote = HeldSetting.instant(stored.get("wrote"));
        List<String> last = new ArrayList<>();
        if (stored.get("last") instanceof List<?> lines) {
            lines.forEach(line -> last.add(String.valueOf(line)));
        }
        return wrote == null ? null : new State(stored.get("runs") instanceof Boolean runs ? runs : null,
            Objects.toString(stored.get("list"), ""), told.longValue(), last,
            stored.get("refusal") instanceof String refusal ? refusal : null, wrote,
            HeldSetting.instant(stored.get("since")), Boolean.TRUE.equals(stored.get("contained")));
    }

    /** @return whether the server's machine said it is a container itself, so it runs no guard */
    public static boolean contained(@NonNull Row server) {
        State state = stateOf(server);
        return state != null && state.contained();
    }

    private static void keep(@NonNull Row server, @NonNull State state, @NonNull Instant at) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runs", state.runs());
        map.put("list", state.list());
        map.put("told", state.told());
        map.put("last", state.last());
        map.put("refusal", state.refusal());
        map.put("wrote", state.wrote().toString());
        map.put("since", state.since() == null ? null : state.since().toString());
        map.put("contained", state.contained());
        HostPreflight.recordKeyed(server, Map.of(KEY, map), at);
    }

    /** @return the line of the server's machine: whether its guard runs, a refusal, what it did last; null for never asked */
    public static @Nullable Microcopy words(@NonNull Row through) {
        State state = stateOf(through);
        if (state == null) {
            return null;
        }
        Chosen chosen = chosenOf(through);
        List<Microcopy> said = new ArrayList<>();
        said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(state.refusal() != null ? "memory_guard_read_refused"
                : state.contained() ? "memory_guard_read_contained"
                : !chosen.on() ? chosen.by() == null ? "memory_guard_read_off" : "memory_guard_read_off_by"
                : Boolean.TRUE.equals(state.runs()) ? "memory_guard_read_on" : "memory_guard_read_rests")
            .withArg("words", Objects.toString(state.refusal(), "")).withArg("by", Objects.toString(chosen.by(), ""))
            .withArg("since", Objects.requireNonNullElse(chosen.at(), state.wrote())));
        if (!state.last().isEmpty()) {
            said.add(Microcopy.literal(" "));
            said.add(Objects.requireNonNullElse(StoredRefusalWords.read(state.last().getFirst()),
                Microcopy.literal(state.last().getFirst())));
        }
        return Microcopy.concat(said);
    }

    /** The read lines of servers' memory guard: one line each, from the record their machine is driven through. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server, all));
            return ServerMachines.line(READ_GUARD, access, through == null ? null : words(through));
        });
    }

    private static @NonNull String aboutOf(@NonNull Row server) {
        return Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID));
    }

    private static @NonNull String nameOf(@NonNull Row server) {
        return ServerMachines.nameOf(ServerMachines.recordsOf(server));
    }
}
