package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.orm.revision.PublicationNote;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A machine's processor boost: left to the machine, or held on or off by Hohenheim through the privileged helper; a
 * switch takes effect in the call that makes it, and each minute beside its fans (ServerCooling) keeps it.
 *
 * AIDEV-NOTE: THE home of the setting: server_set ({@link #fromTool}) and any other part of Hohenheim (a benchmark
 * running with and without it) read it with {@link #of} and switch it with {@link #switchTo}, judged by one
 * {@link #refusal}. One state per MACHINE, on the record it is read and driven through (ServerMachines#shellRecord), as
 * ServerCooling's. What the read says is what the machine said last, never what was asked: the minute's own script
 * reads the files of every way ({@link #READ}, no root needed), the helper's set prints them after it wrote.
 *
 * AIDEV-NOTE: a switch ALWAYS acts on the machine in its call, never judged from the last minute's reading (Gobelijn
 * 2026-12-16: a boost turned on by hand after the minute read it off was answered "off" and nothing written): a hold
 * is written through the helper, whose read-back is the answer; a machine's own choice is read afresh. So a benchmark
 * switching twice inside one minute finds each switch true on the machine when it answers.
 *
 * AIDEV-NOTE: left to the machine (the default) Hohenheim writes nothing, whatever the machine says: a boost turned off
 * by hand stays off. Held, the kernel forgets it at every start: a machine that says otherwise once the helper's own
 * read-back last established what is held is set again and counted; a reading Hohenheim never established (the first
 * minute after a hold that wrote nothing, or one after a refused set) is set again uncounted. Given back, it is set
 * once to what it said when Hohenheim took it, then never
 * written again. The kernel's ways differ in their files: one row of {@link #WAYS} each, the helper's BOOST_WAYS bound
 * to them (PrivilegedHelperDriftTest); the first row whose files the machine has is its way. A way of several files
 * (one per policy) reads on while any of them is on, and is set whole, one value for all.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ProcessorBoost {

    /** The capabilities key of a machine's state, on the record it is driven through. */
    static final String KEY = "processor_boost";

    /** The capabilities key of the choice, who made it and when, on the same record. */
    static final String CHOSEN_KEY = "processor_boost_chosen";

    /** server_set's argument: the machine's choice, {@link #CHOICES} by token. */
    public static final String BOOST = "processor_boost";

    /** server_set's entry for {@link #BOOST}. */
    public static final FormEntry BOOST_ENTRY = Plain.of(StringField.builder(BOOST)
        .help(HohenheimMicrocopy.HELP.of("server_processor_boost")).build());

    /** The read line this says. */
    public static final String READ_BOOST = "processor_boost";

    /** Where the kernel keeps the processor's settings: every way's files lie below it (the helper's BOOST_CPU). */
    public static final String CPU = "/sys/devices/system/cpu";

    /** What the helper's set takes and prints for a boost on. */
    public static final String ON = "on";

    /** What the helper's set takes and prints for a boost off. */
    public static final String OFF = "off";

    /**
     * One way a kernel offers the boost.
     *
     * @param token   its name, as the minute's read and the helper say it
     * @param files   its files below {@link #CPU}, a shell pattern
     * @param onValue what each file holds while the processor boosts: 1, or 0 for a file that says "no turbo"
     */
    public record Way(@NonNull String token, @NonNull String files, @NonNull String onValue) {

        /** @return what each file holds while the processor does not boost */
        public @NonNull String offValue() {
            return "1".equals(this.onValue) ? "0" : "1";
        }

        /** @return its row of the helper's BOOST_WAYS, {@code <token>:<files>:<on value>} */
        public @NonNull String helperRow() {
            return this.token + ":" + this.files + ":" + this.onValue;
        }
    }

    /** One file for the whole machine: acpi-cpufreq, and amd-pstate since Linux 6.11. */
    public static final Way GLOBAL = new Way("global", "cpufreq/boost", "1");

    /** One file per frequency policy, where no file speaks for the whole machine. */
    public static final Way POLICY = new Way("policy", "cpufreq/policy*/boost", "1");

    /** intel_pstate's own file, which says the opposite: 1 is no boost. */
    public static final Way NO_TURBO = new Way("no_turbo", "intel_pstate/no_turbo", "0");

    /** Every way, the first a machine has its files of being its way. */
    public static final List<Way> WAYS = List.of(GLOBAL, POLICY, NO_TURBO);

    /**
     * What an operator chose for a machine's boost.
     *
     * @param holds what Hohenheim holds it at, null where the machine decides and Hohenheim writes nothing
     */
    public record Choice(@NonNull String token, @Nullable Boolean holds) {

        /** @return its answer on a server's page: Left to the machine, Kept on, Kept off */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_choice_" + this.token);
        }

        /** @return the one sentence a server's page shows under the choice while this answer is picked */
        public @NonNull Microcopy sentence() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_sentence_" + this.token);
        }
    }

    /** The default: the machine decides. */
    public static final Choice MACHINE = new Choice("machine", null);

    /** Hohenheim holds it on. */
    public static final Choice HELD_ON = new Choice(ON, true);

    /** Hohenheim holds it off: cooler, a little slower. */
    public static final Choice HELD_OFF = new Choice(OFF, false);

    /** Every choice, in the order offered (board FO187 screen 6). */
    public static final List<Choice> CHOICES = List.of(MACHINE, HELD_ON, HELD_OFF);

    /**
     * The choice of a machine, as last made.
     *
     * @param by whom, as a person reads it; null for the default, or a choice no person made
     * @param at when; null for the default
     */
    public record Chosen(@NonNull Choice choice, @Nullable String by, @Nullable Instant at) {
    }

    /**
     * What the minute's read found.
     *
     * @param way the machine's way, null for a processor that offers none
     * @param on  whether it boosts now, null where a file of its way said neither
     */
    public record Found(@Nullable Way way, @Nullable Boolean on) {
    }

    /** Why the boost was not set as chosen, in the helper's words, since when. */
    public record Refusal(@NonNull String words, @NonNull Instant since) {
    }

    /**
     * A machine's boost as it was last read or set.
     *
     * @param way         its way's token, null for a processor that offers none
     * @param on          whether it boosts, as the machine last said it; null for not known
     * @param taken       what it said when Hohenheim took it ({@link #ON} or {@link #OFF}), null while not taken
     * @param since       when Hohenheim took it
     * @param again       how often the machine said otherwise after the helper's read-back established what is held,
     *                    each time set again
     * @param againAt     the last time it did
     * @param refusal     why it was not set as chosen at the last try, null where it was
     * @param established whether the helper's own read-back last established what is held, and no reading since said
     *                    otherwise: only then is a reading that differs a change back
     */
    public record State(@Nullable String way, @Nullable Boolean on, @Nullable String taken, @Nullable Instant since,
                        int again, @Nullable Instant againAt, @Nullable Refusal refusal, @NonNull Instant at,
                        boolean established) {
    }

    /**
     * A machine's boost as a screen, a read or another part of Hohenheim needs it.
     *
     * @param machine its machine's name
     * @param state   as it was last read or set, null for a machine never read
     * @param chosen  what was chosen, by whom, when
     */
    public record Boost(@NonNull String machine, @Nullable State state, @NonNull Chosen chosen) {

        /** @return whether the machine's processor offers a boost Hohenheim can set; false where not read yet */
        public boolean offered() {
            return this.state != null && this.state.way() != null;
        }

        /** @return whether it boosts, as the machine said it last; null for not known or not offered */
        public @Nullable Boolean on() {
            return this.offered() ? Objects.requireNonNull(this.state).on() : null;
        }

        /** @return the one line of its read; null for a machine never read */
        public @Nullable Microcopy words() {
            return ProcessorBoost.words(this);
        }

        /**
         * @return the line of the Processor's row on a server's page (board FO187 screen 6): what the machine says,
         *         then what Hohenheim holds since when and by whom, how often it was found changed and set back, a
         *         refusal; null where the processor offers none or was never read ({@link #absentWords})
         */
        public @Nullable Microcopy pageWords() {
            return ProcessorBoost.pageWords(this);
        }

        /** @return whether its page line stands under the Processor's row while the row is shut: Hohenheim acts on it */
        public boolean stands() {
            return this.offered() && (this.chosen.choice().holds() != null
                || Objects.requireNonNull(this.state).taken() != null || this.state.refusal() != null);
        }

        /**
         * @return why a server's page offers no choice of its boost, in one line under its temperatures: never read,
         *         or a processor that offers none; null where it offers one
         */
        public @Nullable Microcopy absentWords() {
            if (this.offered()) {
                return null;
            }
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(this.state == null ? "boost_page_not_read"
                : "boost_page_not_offered").withArg("server", this.machine);
        }
    }

    /** The part of the minute's script that reads every way's files: one {@code <way> <value>} line per file. */
    public static final String READ = read();

    private ProcessorBoost() {
    }

    private static @NonNull String read() {
        StringBuilder script = new StringBuilder("echo '" + HostReadings.MARK + "boost'; ");
        for (Way way : WAYS) {
            script.append("for f in ").append(CPU).append('/').append(way.files())
                .append("; do if [ -e \"$f\" ]; then echo \"").append(way.token())
                .append(" $(cat \"$f\" 2>/dev/null || echo -)\"; fi; done; ");
        }
        return script.toString();
    }

    /** @return the helper's BOOST_WAYS: every way's row, space separated */
    public static @NonNull String helperWays() {
        return WAYS.stream().map(Way::helperRow).collect(Collectors.joining(" "));
    }

    /** @return what the lines of the minute's boost part say: the first way with a file there, and whether it boosts */
    static @NonNull Found found(@NonNull List<String> lines) {
        for (Way way : WAYS) {
            boolean seen = false;
            boolean on = false;
            boolean known = true;
            for (String line : lines) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length != 2 || !fields[0].equals(way.token())) {
                    continue;
                }
                seen = true;
                if (fields[1].equals(way.onValue())) {
                    on = true;
                } else if (!fields[1].equals(way.offValue())) {
                    known = false;
                }
            }
            if (seen) {
                return new Found(way, on ? Boolean.TRUE : known ? Boolean.FALSE : null);
            }
        }
        return new Found(null, null);
    }

    /** @return the way a token names, null for one this build does not know */
    static @Nullable Way wayOf(@Nullable Object token) {
        for (Way way : WAYS) {
            if (way.token().equals(token)) {
                return way;
            }
        }
        return null;
    }

    /** @return the choice a token names, null for one this build does not know */
    public static @Nullable Choice choiceOf(@Nullable Object token) {
        for (Choice choice : CHOICES) {
            if (choice.token().equals(token)) {
                return choice;
            }
        }
        return null;
    }

    /** @return the choice of the record's machine; the machine's for none, or one this build does not know */
    public static @NonNull Chosen chosenOf(@NonNull Row record) {
        if (record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
                && capabilities.get(CHOSEN_KEY) instanceof Map<?, ?> stored) {
            Choice choice = choiceOf(stored.get("choice"));
            if (choice != null) {
                return new Chosen(choice, stored.get("by") instanceof String by ? by : null, instant(stored.get("at")));
            }
        }
        return new Chosen(MACHINE, null, null);
    }

    // -- the minute and the switch -----------------------------------------------------------------------------------

    /**
     * Settles a machine's minute: a boost held set where the machine says otherwise (counted where it said what is
     * held the minute before), one given back set to what the machine said when taken; recorded on the record given
     * (not saved) only where it is the one the machine is driven through and the minute read its boost.
     */
    public static void settle(@NonNull Row server, HostReadings.@NonNull Reading reading, @NonNull Instant at) {
        Found found = reading.boost();
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (found == null || through == null || !Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID))) {
            return;
        }
        State state = settled(server, found.way(), found.on(), chosenOf(server).choice(), stateOf(server), at, false);
        HostPreflight.recordKeyed(server, Map.of(KEY, toMap(state)), at);
    }

    /**
     * @param switching whether a switch made in a call asks it: a hold or a give back is then written whatever
     *                  {@code on} says, and a set the helper refused leaves the machine's boost not known
     * @return the machine's state once Hohenheim did what {@code chosen} asks of what it says, through the helper
     */
    private static @NonNull State settled(@NonNull Row through, @Nullable Way way, @Nullable Boolean on,
                                          @NonNull Choice chosen, @Nullable State before, @NonNull Instant at,
                                          boolean switching) {
        String taken = before == null ? null : before.taken();
        Instant since = before == null ? null : before.since();
        int again = before == null ? 0 : before.again();
        Instant againAt = before == null ? null : before.againAt();
        Instant refusedSince = before != null && before.refusal() != null ? before.refusal().since() : at;
        boolean established = before != null && before.established();
        Refusal refusal = null;
        Boolean holds = chosen.holds();
        if (way != null && holds != null) {
            if (taken == null && on != null) {
                taken = on ? ON : OFF;
                since = at;
                established = false;
            }
            if (taken != null && (switching || !holds.equals(on))) {
                boolean changedBack = !switching && established && on != null;
                HostShell.Result result = set(through, way, holds ? ON : OFF);
                if (result.ok()) {
                    on = said(result.text(), way);
                    established = holds.equals(on);
                    if (changedBack) {
                        again++;
                        againAt = at;
                    }
                } else {
                    refusal = new Refusal(refused(result), refusedSince);
                    established = false;
                    on = switching ? null : on;
                }
            } else if (taken == null) {
                established = false;
            }
        } else {
            established = false;
            if (way != null && taken != null) {
                boolean given = !switching && Objects.equals(on, ON.equals(taken));
                if (!given) {
                    HostShell.Result result = set(through, way, taken);
                    if (result.ok()) {
                        on = said(result.text(), way);
                        given = true;
                    } else {
                        refusal = new Refusal(refused(result), refusedSince);
                        on = switching ? null : on;
                    }
                }
                if (given) {
                    taken = null;
                    since = null;
                    again = 0;
                    againAt = null;
                }
            }
        }
        return new State(way == null ? null : way.token(), on, taken, since, again, againAt, refusal, at,
            established);
    }

    /**
     * @return the machine's state once a switch to {@code asked} acted on it in the call: a hold or a give back set
     *         through the helper, the answer its read-back; what it says read afresh where nothing is taken yet, which
     *         a first hold takes it at
     */
    private static @NonNull State switched(@NonNull Row through, @NonNull Choice asked, @NonNull State before,
                                           @NonNull Instant at) {
        Way way = wayOf(before.way());
        Boolean on = null;
        if (before.taken() == null) {
            HostShell.Result read = HostShell.forHost(through).run(READ, 30);
            if (read.ok()) {
                Found found = found(read.text().lines().toList());
                way = found.way();
                on = found.on();
            }
        }
        return settled(through, way, on, asked, before, at, true);
    }

    private static HostShell.@NonNull Result set(@NonNull Row server, @NonNull Way way, @NonNull String value) {
        HostShell shell = HostShell.forHost(server);
        return shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.PROCESSOR_BOOST, "set",
            way.token(), value), 30);
    }

    /** @return whether the machine boosts after a set, as the helper's last line says it; null where it says neither */
    private static @Nullable Boolean said(@NonNull String text, @NonNull Way way) {
        String last = PrivilegedHelper.saidBy(text);
        return last.equals("boost " + way.token() + " " + ON) ? Boolean.TRUE
            : last.equals("boost " + way.token() + " " + OFF) ? Boolean.FALSE : null;
    }

    private static @NonNull String refused(HostShell.@NonNull Result result) {
        String said = PrivilegedHelper.saidBy(result.text());
        Blast.log("PROCESSOR BOOST: the helper did not set it -", said);
        return said.isBlank() ? "-" : said;
    }

    /**
     * @return why {@code asked} cannot be chosen for the server's machine now, in words; null where it can: holding it
     *         needs a machine read at least once, a processor that offers it and a helper that sets it; the machine's
     *         own choice is never refused
     */
    public static @Nullable Microcopy refusal(@NonNull Row server, @NonNull Choice asked) {
        if (asked.holds() == null) {
            return null;
        }
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        State state = through == null ? null : stateOf(through);
        if (through == null || state == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("boost_not_read").withArg("server",
                ServerCooling.machineName(server));
        }
        if (state.way() == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("boost_not_offered").withArg("server",
                ServerCooling.machineName(server));
        }
        return PrivilegedHelperCheck.verbRefusal(through, PrivilegedHelper.Verb.PROCESSOR_BOOST);
    }

    /**
     * Switches the server's machine to {@code asked} at once: the choice stored with who made it, the machine set
     * through the helper (or read afresh, left to it) in this call, and saved.
     *
     * @return the machine's boost as it is now, as the machine said it in this call
     * @throws Violations naming {@link #BOOST} with {@link #refusal}'s words
     */
    public static @NonNull Boost switchTo(@NonNull Row server, @NonNull Choice asked) {
        Microcopy refused = refusal(server, asked);
        if (refused != null) {
            throw Violations.ofField(BOOST, asked.token(), refused);
        }
        apply(server, asked);
        return of(Objects.requireNonNull(Models.get(HostModel.class).findById(server.get(HostModel.ID))));
    }

    /**
     * server_set's {@code processor_boost}: the machine's choice, judged before anything is written and switched at
     * once after the call's other settings, on the record the machine is driven through.
     *
     * @throws Violations naming {@link #BOOST} for a choice that is none, and with {@link #refusal}'s words
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        Choice asked = choiceOf(String.valueOf(text).trim());
        if (asked == null) {
            throw Violations.ofField(BOOST, text, HohenheimMicrocopy.VIOLATIONS.of("boost_unknown")
                .withArg("value", String.valueOf(text).trim()));
        }
        Microcopy refused = refusal(server, asked);
        if (refused != null) {
            throw Violations.ofField(BOOST, text, refused);
        }
        return () -> apply(server, asked);
    }

    /** Stores the choice on the machine's record with who made it, acts on the machine in the call, saves. */
    private static void apply(@NonNull Row server, @NonNull Choice asked) {
        Row known = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (known == null) {
            return;
        }
        HostModel servers = Models.get(HostModel.class);
        Row through = Objects.requireNonNull(servers.findById(known.get(HostModel.ID)));
        Instant at = Now.instant();
        Map<String, Object> chosen = new LinkedHashMap<>();
        chosen.put("choice", asked.token());
        chosen.put("by", person());
        chosen.put("at", at.toString());
        Map<String, Object> keyed = new LinkedHashMap<>();
        keyed.put(CHOSEN_KEY, chosen);
        State before = stateOf(through);
        if (before != null && !Objects.equals(chosenOf(through).choice().holds(), asked.holds())) {
            // The count of changes back belongs to the hold it was made under: a new hold starts it again.
            before = new State(before.way(), before.on(), before.taken(), before.since(), 0, null, before.refusal(),
                before.at(), before.established());
        }
        if (before != null) {
            keyed.put(KEY, toMap(switched(through, asked, before, at)));
        }
        HostPreflight.recordKeyed(through, keyed, at);
        servers.save(through);
    }

    /** @return who makes the call, named as history names them; null where nobody is attributed */
    private static @Nullable String person() {
        PublicationNote.Contributor who = PublicationNote.Contributor.of(Accountability.current());
        return who == null ? null : who.label();
    }

    // -- what is stored ----------------------------------------------------------------------------------------------

    /** @return the machine state kept on a record, null where none is (another record of the machine keeps it) */
    public static @Nullable State stateOf(@NonNull Row record) {
        if (!(record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        Instant at = instant(stored.get("at"));
        if (at == null) {
            return null;
        }
        Refusal refusal = null;
        if (stored.get("refusal") instanceof Map<?, ?> one && one.get("words") instanceof String words
                && instant(one.get("since")) != null) {
            refusal = new Refusal(words, Objects.requireNonNull(instant(one.get("since"))));
        }
        Way way = wayOf(stored.get("way"));
        String taken = ON.equals(stored.get("taken")) ? ON : OFF.equals(stored.get("taken")) ? OFF : null;
        Integer again = stored.get("again") instanceof Number number ? number.intValue() : null;
        return new State(way == null ? null : way.token(), stored.get("on") instanceof Boolean on ? on : null,
            taken, taken == null ? null : instant(stored.get("since")), again == null ? 0 : again,
            instant(stored.get("again_at")), refusal, at, Boolean.TRUE.equals(stored.get("established")));
    }

    private static @NonNull Map<String, Object> toMap(@NonNull State state) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("way", state.way());
        map.put("on", state.on());
        map.put("taken", state.taken());
        map.put("since", state.since() == null ? null : state.since().toString());
        map.put("again", state.again());
        map.put("again_at", state.againAt() == null ? null : state.againAt().toString());
        if (state.refusal() != null) {
            Map<String, Object> refusal = new LinkedHashMap<>();
            refusal.put("words", state.refusal().words());
            refusal.put("since", state.refusal().since().toString());
            map.put("refusal", refusal);
        }
        map.put("at", state.at().toString());
        map.put("established", state.established());
        return map;
    }

    // -- what a person reads -----------------------------------------------------------------------------------------

    /** @return the server's machine's boost: what it says, what was chosen, by whom and when */
    public static @NonNull Boost of(@NonNull Row server) {
        return of(server, Models.get(HostModel.class).find().all(), HostModel.localHostId());
    }

    /**
     * {@link #of(Row)} with every server record and the controller's own record's id (HostModel.localHostId) read
     * once by the caller for many servers; no query.
     */
    public static @NonNull Boost of(@NonNull Row server, @NonNull Collection<Row> all, int controllerId) {
        List<Row> records = ServerMachines.recordsOf(server, all);
        Row through = ServerMachines.shellRecord(records);
        return new Boost(ServerMachines.nameOf(records, controllerId), through == null ? null : stateOf(through),
            through == null ? new Chosen(MACHINE, null, null) : chosenOf(through));
    }

    /**
     * @return the one line of a machine's boost: on or off as it said last, left to it or held by Hohenheim since when
     *         and by whom, how often it changed back, a refusal; or not offered; null for a machine never read
     */
    private static @Nullable Microcopy words(@NonNull Boost boost) {
        State state = boost.state();
        if (state == null) {
            return null;
        }
        if (state.way() == null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_not_offered");
        }
        Microcopy now = onWords(state.on());
        Chosen chosen = boost.chosen();
        Boolean holds = chosen.choice().holds();
        Microcopy line;
        if (holds != null && state.since() != null) {
            Instant since = chosen.at() != null ? chosen.at() : state.since();
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of(chosen.by() == null ? "boost_read_held" : "boost_read_held_by")
                .withArg("state", now).withArg("held", onWords(holds)).withArg("since", since)
                .withArg("by", Objects.toString(chosen.by(), "")).withArg("token", chosen.choice().token());
        } else if (holds != null) {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_held_next").withArg("state", now)
                .withArg("held", onWords(holds)).withArg("token", chosen.choice().token());
        } else if (state.taken() != null) {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_giving_back").withArg("state", now)
                .withArg("found", onWords(ON.equals(state.taken()))).withArg("token", chosen.choice().token());
        } else {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_machine").withArg("state", now)
                .withArg("token", chosen.choice().token());
        }
        List<Microcopy> said = new ArrayList<>(List.of(line));
        if (state.again() > 0 && state.againAt() != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_again").withArg("count", state.again())
                .withArg("at", state.againAt()));
        }
        if (state.refusal() != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_refused")
                .withArg("since", state.refusal().since()).withArg("words", state.refusal().words()));
        }
        return Microcopy.concat(said);
    }

    private static @NonNull Microcopy onWords(@Nullable Boolean on) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of(on == null ? "boost_not_known" : on ? "boost_on" : "boost_off");
    }

    private static @Nullable Microcopy pageWords(@NonNull Boost boost) {
        if (!boost.offered()) {
            return null;
        }
        State state = Objects.requireNonNull(boost.state());
        List<Microcopy> said = new ArrayList<>();
        said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(state.on() == null ? "boost_page_not_known"
            : state.on() ? "boost_page_on" : "boost_page_off"));
        Chosen chosen = boost.chosen();
        Boolean holds = chosen.choice().holds();
        if (holds != null && state.since() != null) {
            Instant since = chosen.at() != null ? chosen.at() : state.since();
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(chosen.by() == null ? "boost_page_held"
                    : "boost_page_held_by").withArg("held", onWords(holds)).withArg("since", since)
                .withArg("by", Objects.toString(chosen.by(), "")));
        } else if (holds != null) {
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_page_held_next").withArg("held", onWords(holds)));
        } else if (state.taken() != null) {
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_page_giving_back")
                .withArg("found", onWords(ON.equals(state.taken()))));
        }
        if (holds != null && state.again() > 0 && state.againAt() != null) {
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_page_again").withArg("found", onWords(!holds))
                .withArg("held", onWords(holds)).withArg("count", state.again()).withArg("at", state.againAt()));
        }
        if (state.refusal() != null) {
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_refused")
                .withArg("since", state.refusal().since()).withArg("words", state.refusal().words()));
        }
        List<Microcopy> spaced = new ArrayList<>();
        for (Microcopy one : said) {
            if (!spaced.isEmpty()) {
                spaced.add(Microcopy.literal(" "));
            }
            spaced.add(one);
        }
        return Microcopy.concat(spaced);
    }

    /** @return what server_set says after it switched the boost: the machine's line as it is now; null for none */
    public static @Nullable Microcopy saidAfterSwitch(@NonNull Row server, @NonNull Collection<String> changed) {
        return changed.contains(BOOST) ? of(server).words() : null;
    }

    /** The read lines of servers' processor boost: one line each, from the record their machine is driven through. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) ->
            ServerMachines.line(READ_BOOST, access, of(server, all, controllerId).words()));
    }

    private static @Nullable Instant instant(@Nullable Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
