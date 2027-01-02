package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * A graphics card's speed: left to the card, or kept at its driver's lowest by Hohenheim through the privileged helper
 * (the processor's boost's mechanism, HeldSetting); set in the call that chooses it, and held each minute beside the
 * fans (ServerCooling), also after the machine restarts.
 *
 * AIDEV-NOTE: a card is named by what does not change at a boot, its PCI address AND its {@code <vendor>:<device>}
 * together ({@link Card#identity}), never by cardN: a choice applies only to the card it was made for. One whose card
 * the minute does not find is said gone and set on no other card, and the helper itself refuses a write where the ids
 * at the address differ. One state per card, on the record the machine is driven through (ServerMachines#shellRecord),
 * as the boost's; server_set names a card by its address alone and the choice pins the ids found there.
 *
 * AIDEV-NOTE: only a driver of {@link #DRIVERS} is offered, and the helper writes only {@link #LEVELS}: never high, a
 * clock table or a profile. A card found at another level (set outside Hohenheim) is therefore never taken, as it could
 * not be given back: a switch to keep it at its lowest is refused in words, and a hold waits while it says that.
 * Gobelijn's RX 6700 XT at low (2026-12-17): 500 MHz, at most 43 W, its junction at 61 under work that took it to 115.
 *
 * AIDEV-NOTE: a card that sleeps is neither asked its level nor set, as either wakes it (HostReadings): what is held
 * of it stands, its level is not known, and a choice made meanwhile is set at the first minute that finds it awake.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CardSpeed {

    /** The capabilities key of each card's state, on the record the machine is driven through. */
    static final String KEY = "graphics_speed";

    /** The capabilities key of each card's choice, who made it and when, on the same record. */
    static final String CHOSEN_KEY = "graphics_speed_chosen";

    /** server_set's argument: each card's choice, {@code <pci address>=<choice>}, comma separated. */
    public static final String SPEED = "graphics_speed";

    /** server_set's entry for {@link #SPEED}. */
    public static final FormEntry SPEED_ENTRY = Plain.of(StringField.builder(SPEED)
        .help(HohenheimMicrocopy.HELP.of("server_graphics_speed")).build());

    /** The read line this says. */
    public static final String READ_SPEED = "graphics_speed";

    /** The minute's part this reads. */
    static final String PART = "card_speed";

    /** Where the kernel lists the machine's PCI devices, each a folder named by its address (the helper's CARD_PCI). */
    public static final String PCI = "/sys/bus/pci/devices";

    /** The file a card's driver takes its performance level in (the helper's CARD_LEVEL_FILE). */
    public static final String LEVEL_FILE = "power_dpm_force_performance_level";

    /** The drivers whose speed Hohenheim sets (the helper's CARD_DRIVERS). */
    public static final List<String> DRIVERS = List.of("amdgpu");

    /** The level at which the driver chooses the speed itself: the kernel's own at every start. */
    public static final String AUTO = "auto";

    /** The driver's lowest speed. */
    public static final String LOW = "low";

    /** The only levels the helper writes (its CARD_LEVELS): a hold's, and those a card may be given back at. */
    public static final List<String> LEVELS = List.of(AUTO, LOW);

    private static final Pattern ADDRESS = Pattern.compile("[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\\.[0-7]");

    private static final Pattern IDS = Pattern.compile("[0-9a-f]{4}:[0-9a-f]{4}");

    /**
     * What an operator chose for a card's speed.
     *
     * @param holds the level Hohenheim holds it at, null where the card decides and Hohenheim writes nothing
     */
    public record Choice(@NonNull String token, @Nullable String holds) {

        /** @return its answer on a server's page: Left to the card, Kept at its lowest speed */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_choice_" + this.token);
        }

        /** @return the one sentence a server's page shows under the choice while this answer is picked */
        public @NonNull Microcopy sentence() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_sentence_" + this.token);
        }
    }

    /** The default: the card's driver decides. */
    public static final Choice CARD = new Choice("card", null);

    /** Hohenheim keeps it at its driver's lowest speed: cool, and everything that uses it slower. */
    public static final Choice LOWEST = new Choice("lowest", LOW);

    /** Every choice, in the order offered. */
    public static final List<Choice> CHOICES = List.of(CARD, LOWEST);

    /**
     * A card whose driver takes a performance level, as the minute's read found it.
     *
     * @param address its PCI address
     * @param ids     its {@code <vendor>:<device>}
     * @param driver  its driver now, null for none
     * @param level   its level as its file says it, null where it said none or sleeps
     * @param asleep  whether it sleeps now, so that its level was not asked
     */
    public record Card(@NonNull String address, @NonNull String ids, @Nullable String driver, @Nullable String level,
                       boolean asleep) {

        /** @return what names it across boots: its address and its ids together */
        public @NonNull String identity() {
            return identityOf(this.address, this.ids);
        }

        /** @return whether Hohenheim sets its speed: its driver is one of {@link #DRIVERS} */
        public boolean offered() {
            return this.driver != null && DRIVERS.contains(this.driver);
        }
    }

    /**
     * The choice of a card, as last made.
     *
     * @param by whom, as a person reads it; null for a choice no person made
     */
    public record Chosen(@NonNull Choice choice, @Nullable String by, @Nullable Instant at) {
    }

    /**
     * A card's speed as it was last read or set.
     *
     * @param held what Hohenheim holds of it, its {@code said} the card's level
     * @param at   when it was last read or set
     * @param gone since when the minute has not found this card, null while it does
     */
    public record State(@NonNull Card card, HeldSetting.@NonNull Held held, @NonNull Instant at,
                        @Nullable Instant gone) {
    }

    /**
     * A card's speed as a screen, a read or another part of Hohenheim needs it.
     *
     * @param name   the card as the temperatures name it
     * @param chosen what was chosen for it, by whom, when
     */
    public record Speed(@NonNull Microcopy name, @NonNull State state, @NonNull Chosen chosen) {

        /** @return whether its line stands under its row while the row is shut: Hohenheim acts on it */
        public boolean stands() {
            HeldSetting.Held held = this.state.held();
            return this.state.card().offered() && (this.chosen.choice().holds() != null || held.taken() != null
                || held.refusal() != null);
        }

        /** @return the line of its row on a server's page: what the card says, what Hohenheim does with it */
        public @NonNull Microcopy pageWords() {
            return CardSpeed.pageWords(this);
        }

        /** @return its words in the server's read */
        public @NonNull Microcopy readWords() {
            return CardSpeed.readWords(this);
        }
    }

    /**
     * The part of the minute's script that reads every card whose driver takes a performance level, no root needed:
     * one {@code <address> <vendor>:<device> <driver> <level>} line each, {@code -} for what it did not say and
     * {@link HostReadings#SLEEPS} for the level of a card that sleeps, whose file is not opened.
     */
    public static final String READ = HostReadings.ASLEEP + "echo '" + HostReadings.MARK + PART + "'; for f in " + PCI
        + "/*/" + LEVEL_FILE
        + "; do [ -e \"$f\" ] || continue; d=${f%/*}; v=$(cat \"$d/vendor\" 2>/dev/null || echo -); "
        + "p=$(cat \"$d/device\" 2>/dev/null || echo -); r=$(readlink \"$d/driver\" 2>/dev/null || echo -); "
        + "echo \"${d##*/} ${v#0x}:${p#0x} ${r##*/} $(if asleep \"$d\"; then echo " + HostReadings.SLEEPS
        + "; else cat \"$f\" 2>/dev/null || echo -; fi)\"; done; ";

    private CardSpeed() {
    }

    /** @return the cards the lines of the minute's part name; a line naming no address and ids says nothing */
    static @NonNull List<Card> found(@NonNull List<String> lines) {
        List<Card> cards = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length != 4 || !ADDRESS.matcher(fields[0]).matches() || !IDS.matcher(fields[1]).matches()) {
                continue;
            }
            boolean asleep = HostReadings.SLEEPS.equals(fields[3]);
            cards.add(new Card(fields[0], fields[1], "-".equals(fields[2]) ? null : fields[2],
                asleep || "-".equals(fields[3]) ? null : fields[3], asleep));
        }
        return cards;
    }

    private static @NonNull String identityOf(@NonNull String address, @NonNull String ids) {
        return address + " " + ids;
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

    /**
     * @return each card's choice on the record, by identity; a choice this build does not know is left out, which
     *         leaves the card to itself
     */
    public static @NonNull Map<String, Chosen> chosenOf(@NonNull Row record) {
        Map<String, Chosen> chosen = new TreeMap<>();
        if (record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
                && capabilities.get(CHOSEN_KEY) instanceof Map<?, ?> stored) {
            stored.forEach((identity, kept) -> {
                Choice choice = kept instanceof Map<?, ?> one ? choiceOf(one.get("choice")) : null;
                if (choice != null) {
                    Map<?, ?> one = (Map<?, ?>) kept;
                    chosen.put(String.valueOf(identity), new Chosen(choice, HeldSetting.by(one),
                        HeldSetting.instant(one.get("at"))));
                }
            });
        }
        return chosen;
    }

    // -- the minute and the switch -------------------------------------------------------------------------------------

    /**
     * Settles a machine's minute: each card held at its lowest set where it says otherwise (counted where the helper's
     * read-back established it the minute before), one given back set to what it said when taken, one not found kept
     * as gone while a choice names it; recorded on the record given (not saved) only where it is the one the machine
     * is driven through and the minute read its cards.
     */
    public static void settle(@NonNull Row server, HostReadings.@NonNull Reading reading, @NonNull Instant at) {
        List<Card> cards = reading.graphics();
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (cards == null || through == null || !Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID))) {
            return;
        }
        Map<String, Chosen> chosen = chosenOf(server);
        Map<String, State> before = statesOf(server);
        Map<String, Object> after = new TreeMap<>();
        Set<String> found = new HashSet<>();
        for (Card card : cards) {
            found.add(card.identity());
            Chosen choice = chosen.get(card.identity());
            State was = before == null ? null : before.get(card.identity());
            HeldSetting.Held held = card.asleep() ? was == null ? NOTHING_HELD : was.held().unasked()
                : HeldSetting.settled(writer(server, card), card.offered(), card.level(),
                    choice == null ? null : choice.choice().holds(), LEVELS::contains, was == null ? null : was.held(),
                    at, false, "the speed of the card at " + card.address());
            after.put(card.identity(), toMap(new State(card, held, at, null)));
        }
        if (before != null) {
            before.forEach((identity, was) -> {
                // Not found: kept while a choice holds it or Hohenheim took it, said gone, set on no other card.
                Chosen choice = chosen.get(identity);
                if (!found.contains(identity) && (choice != null && choice.choice().holds() != null
                        || was.held().taken() != null)) {
                    after.put(identity, toMap(new State(was.card(), was.held(), was.at(),
                        was.gone() != null ? was.gone() : at)));
                }
            });
        }
        HostPreflight.recordKeyed(server, Map.of(KEY, after), at);
    }

    /** What is held of a card that sleeps and was never read awake. */
    private static final HeldSetting.Held NOTHING_HELD = new HeldSetting.Held(null, null, null, 0, null, null, false);

    /** @return how a card's speed is set: through the helper's card-speed arm, its answer the level read back */
    private static HeldSetting.@NonNull Writer writer(@NonNull Row server, @NonNull Card card) {
        return new HeldSetting.Writer() {
            @Override
            public HostShell.@NonNull Result write(@NonNull String value) {
                HostShell shell = HostShell.forHost(server);
                return shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.CARD_SPEED, "set",
                    card.address(), card.ids(), value), 30);
            }

            @Override
            public @Nullable String said(@NonNull String text) {
                String last = PrivilegedHelper.saidBy(text);
                String start = "card " + card.address() + " ";
                String level = last.startsWith(start) ? last.substring(start.length()) : null;
                return level != null && LEVELS.contains(level) ? level : null;
            }
        };
    }

    /**
     * @return why {@code asked} cannot be chosen for the card at {@code address} now, in words; null where it can:
     *         keeping it at its lowest needs the card read and found now, a driver Hohenheim sets, a level it could
     *         give back and a helper that sets it; giving a card back is never refused where a choice names it
     */
    public static @Nullable Microcopy refusal(@NonNull Row server, @NonNull String address, @NonNull Choice asked) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        Map<String, State> states = through == null ? null : statesOf(through);
        String machine = ServerCooling.machineName(server);
        if (states == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("card_speed_not_read").withArg("server", machine);
        }
        State state = at(states, address);
        if (state == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("card_speed_no_card").withArg("server", machine)
                .withArg("address", address);
        }
        if (asked.holds() == null) {
            return null;
        }
        Card card = state.card();
        if (state.gone() != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("card_speed_card_gone").withArg("server", machine)
                .withArg("address", address);
        }
        if (!card.offered()) {
            return HohenheimMicrocopy.VIOLATIONS.of("card_speed_not_offered").withArg("server", machine)
                .withArg("address", address).withArg("driver", Objects.toString(card.driver(), "-"));
        }
        if (state.held().taken() == null && card.level() != null && !LEVELS.contains(card.level())) {
            return HohenheimMicrocopy.VIOLATIONS.of("card_speed_found_other").withArg("server", machine)
                .withArg("address", address).withArg("level", card.level());
        }
        return PrivilegedHelperCheck.verbRefusal(Objects.requireNonNull(through), PrivilegedHelper.Verb.CARD_SPEED);
    }

    /** @return the card at an address: the one found there now, else one that was and is gone; null for none */
    private static @Nullable State at(@NonNull Map<String, State> states, @NonNull String address) {
        State gone = null;
        for (State state : states.values()) {
            if (state.card().address().equals(address)) {
                if (state.gone() == null) {
                    return state;
                }
                gone = gone == null ? state : gone;
            }
        }
        return gone;
    }

    /**
     * server_set's {@code graphics_speed}: each named card's choice, judged before anything is written and switched at
     * once after the call's other settings, on the record the machine is driven through. Cards not named keep theirs.
     *
     * @throws Violations naming {@link #SPEED} for a part naming no card and choice, and with {@link #refusal}'s words
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        Map<String, Choice> asked = new LinkedHashMap<>();
        for (String part : String.valueOf(text).split(",")) {
            String[] pair = part.trim().split("\\s*=\\s*", 2);
            String address = pair.length == 2 ? pair[0].trim().toLowerCase(Locale.ROOT) : "";
            Choice choice = pair.length == 2 ? choiceOf(pair[1].trim()) : null;
            if (!ADDRESS.matcher(address).matches() || choice == null) {
                throw Violations.ofField(SPEED, text, HohenheimMicrocopy.VIOLATIONS.of("card_speed_unreadable")
                    .withArg("part", part.trim()));
            }
            Microcopy refused = refusal(server, address, choice);
            if (refused != null) {
                throw Violations.ofField(SPEED, text, refused);
            }
            asked.put(address, choice);
        }
        return () -> asked.forEach((address, choice) -> apply(server, address, choice));
    }

    /**
     * Stores the choice of the card at the address with who made it, acts on the card in the call (a hold or a give
     * back written through the helper, its answer the read-back; what it says read afresh, which a first hold takes it
     * at), saves; a card that sleeps or did not answer is left alone, its choice set at the first minute that finds it
     * awake; a card gone given back is forgotten, as nothing of it can be written.
     */
    private static void apply(@NonNull Row server, @NonNull String address, @NonNull Choice asked) {
        Row known = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        if (known == null) {
            return;
        }
        HostModel servers = Models.get(HostModel.class);
        Row through = Objects.requireNonNull(servers.findById(known.get(HostModel.ID)));
        Map<String, State> states = statesOf(through);
        State state = states == null ? null : at(states, address);
        if (state == null) {
            return;
        }
        Instant at = Now.instant();
        String identity = state.card().identity();
        Chosen before = chosenOf(through).get(identity);
        State settled = null;
        boolean forgets = state.gone() != null && asked.holds() == null;
        if (state.gone() == null) {
            HeldSetting.Held held = state.held();
            if (!Objects.equals(before == null ? null : before.choice().holds(), asked.holds())) {
                held = held.anew();
            }
            HostShell.Result read = HostShell.forHost(through).run(READ, 30);
            List<Card> afresh = read.ok() ? found(read.text().lines().toList()) : List.of();
            Card now = afresh.stream().filter(one -> one.identity().equals(identity)).findFirst().orElse(null);
            Card card = now == null ? state.card() : now;
            // Written only to a card just found awake: one that did not answer may sleep, and the minute sets it.
            held = now == null || now.asleep() ? held.unasked() : HeldSetting.settled(writer(through, card),
                card.offered(), card.level(), asked.holds(), LEVELS::contains, held, at, true,
                "the speed of the card at " + card.address());
            settled = new State(card, held, at, null);
        }
        // The card was asked meanwhile: its own two entries alone go on the record as it stands now.
        Map<String, Object> choice = HeldSetting.chosen(asked.token(), at);
        Map<String, Object> after = settled == null ? null : toMap(settled);
        ServerRecords.change(through.get(HostModel.ID), stored -> {
            Map<String, Object> chosen = new TreeMap<>(HostPreflight.storedMap(stored, CHOSEN_KEY));
            chosen.put(identity, choice);
            Map<String, Object> kept = new TreeMap<>(HostPreflight.storedMap(stored, KEY));
            if (after != null) {
                kept.put(identity, after);
            } else if (forgets) {
                kept.remove(identity);
            }
            HostPreflight.recordKeyed(stored, Map.of(CHOSEN_KEY, chosen, KEY, kept), at);
        });
    }

    // -- what is stored ------------------------------------------------------------------------------------------------

    /** @return each card's state kept on a record, by identity; null where its cards were never read on it */
    public static @Nullable Map<String, State> statesOf(@NonNull Row record) {
        if (!(record.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)) {
            return null;
        }
        Map<String, State> states = new TreeMap<>();
        stored.forEach((identity, kept) -> {
            if (!(kept instanceof Map<?, ?> one) || !(one.get("address") instanceof String address)
                    || !(one.get("ids") instanceof String ids) || !ADDRESS.matcher(address).matches()
                    || !IDS.matcher(ids).matches()) {
                return;
            }
            Instant at = HeldSetting.instant(one.get("at"));
            if (at == null) {
                return;
            }
            String level = one.get("level") instanceof String said ? said : null;
            Card card = new Card(address, ids, one.get("driver") instanceof String driver ? driver : null, level,
                Boolean.TRUE.equals(one.get("asleep")));
            states.put(card.identity(), new State(card, HeldSetting.held(one, level, LEVELS::contains), at,
                HeldSetting.instant(one.get("gone"))));
        });
        return states;
    }

    private static @NonNull Map<String, Object> toMap(@NonNull State state) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("address", state.card().address());
        map.put("ids", state.card().ids());
        map.put("driver", state.card().driver());
        map.put("level", state.held().said());
        map.put("asleep", state.card().asleep());
        HeldSetting.put(map, state.held());
        map.put("at", state.at().toString());
        map.put("gone", state.gone() == null ? null : state.gone().toString());
        return map;
    }

    // -- what a person reads -------------------------------------------------------------------------------------------

    /**
     * @return each card of the server's machine whose speed was read, found ones first in the order of their addresses,
     *         named as its temperatures name it; none for a machine whose cards were never read
     */
    public static @NonNull List<Speed> of(@NonNull Row server) {
        return of(server, Models.get(HostModel.class).find().all());
    }

    /** {@link #of(Row)} with every server record read once by the caller for many servers; no query. */
    public static @NonNull List<Speed> of(@NonNull Row server, @NonNull Collection<Row> all) {
        List<Row> records = ServerMachines.recordsOf(server, all);
        Row through = ServerMachines.shellRecord(records);
        Map<String, State> states = through == null ? null : statesOf(through);
        if (states == null) {
            return List.of();
        }
        Map<String, Chosen> chosen = chosenOf(through);
        ServerCooling.State cooling = ServerCooling.stateOf(through);
        List<ServerCooling.ThingHeat> things = cooling == null ? List.of() : cooling.things();
        List<Speed> speeds = new ArrayList<>();
        for (State state : states.values()) {
            ServerCooling.ThingHeat heat = cooling == null ? null
                : cooling.thing(ThermalSources.GRAPHICS, state.card().address());
            Microcopy name = heat == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_thing_graphics_at")
                .withArg("device", state.card().address()) : ServerCooling.thingWords(heat, things, records);
            speeds.add(new Speed(name, state, chosen.getOrDefault(state.card().identity(),
                new Chosen(CARD, null, null))));
        }
        speeds.sort((one, other) -> one.state().gone() == null && other.state().gone() != null ? -1
            : one.state().gone() != null && other.state().gone() == null ? 1 : 0);
        return speeds;
    }

    /** @return the card's speed of the server's machine at that address, found or gone; null for none read */
    public static @Nullable Speed of(@NonNull List<Speed> speeds, @NonNull String address) {
        for (Speed speed : speeds) {
            if (speed.state().card().address().equals(address)) {
                return speed;
            }
        }
        return null;
    }

    /**
     * @return a card's level in words: not asked while it sleeps, chosen by its driver, at its lowest, another set
     *         outside Hohenheim, not known
     */
    private static @NonNull Microcopy levelWords(@NonNull Card card, @Nullable String level) {
        return card.asleep() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_level_asleep") : levelWords(level);
    }

    private static @NonNull Microcopy levelWords(@Nullable String level) {
        if (level == null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_level_not_known");
        }
        return LEVELS.contains(level) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_level_" + level)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_level_other").withArg("level", level);
    }

    private static @NonNull Microcopy readWords(@NonNull Speed speed) {
        State state = speed.state();
        Card card = state.card();
        HeldSetting.Held held = state.held();
        Chosen chosen = speed.chosen();
        String token = card.address() + "=" + chosen.choice().token();
        if (state.gone() != null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_read_gone").withArg("ids", card.ids())
                .withArg("address", card.address()).withArg("since", state.gone()).withArg("token", token);
        }
        if (!card.offered()) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_read_not_offered").withArg("card", speed.name())
                .withArg("driver", Objects.toString(card.driver(), "-"));
        }
        Microcopy now = levelWords(card, held.said());
        String holds = chosen.choice().holds();
        Microcopy line;
        if (holds != null && held.since() != null) {
            Instant since = chosen.at() != null ? chosen.at() : held.since();
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of(chosen.by() == null ? "card_speed_read_held"
                    : "card_speed_read_held_by")
                .withArg("card", speed.name()).withArg("state", now).withArg("since", since)
                .withArg("by", Objects.toString(chosen.by(), "")).withArg("token", token);
        } else if (holds != null) {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of(card.asleep() ? "card_speed_read_held_wakes"
                    : waits(held) ? "card_speed_read_waits" : "card_speed_read_held_next")
                .withArg("card", speed.name()).withArg("state", now).withArg("token", token);
        } else if (held.taken() != null) {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of(card.asleep() ? "card_speed_read_giving_back_wakes"
                    : "card_speed_read_giving_back").withArg("card", speed.name())
                .withArg("state", now).withArg("found", levelWords(held.taken())).withArg("token", token);
        } else {
            line = HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_read_card").withArg("card", speed.name())
                .withArg("state", now).withArg("token", token);
        }
        List<Microcopy> said = new ArrayList<>(List.of(line));
        if (held.again() > 0 && held.againAt() != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_again").withArg("count", held.again())
                .withArg("at", held.againAt()));
        }
        if (held.refusal() != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("boost_read_refused")
                .withArg("since", held.refusal().since()).withArg("words", held.refusal().words()));
        }
        return Microcopy.concat(said);
    }

    /** @return whether a hold waits because the card says a level Hohenheim could not give back */
    private static boolean waits(HeldSetting.@NonNull Held held) {
        return held.taken() == null && held.said() != null && !LEVELS.contains(held.said());
    }

    private static @NonNull Microcopy pageWords(@NonNull Speed speed) {
        Chosen chosen = speed.chosen();
        boolean asleep = speed.state().card().asleep();
        HeldSetting.Words words = new HeldSetting.Words() {
            @Override
            public @NonNull Microcopy now(@Nullable String said) {
                return asleep ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_asleep")
                    : said == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_not_known")
                    : LEVELS.contains(said) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_" + said)
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_other").withArg("level", said);
            }

            @Override
            public @NonNull Microcopy held(@NonNull Instant since, @Nullable String by) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of(by == null ? "card_speed_page_held"
                    : "card_speed_page_held_by").withArg("since", since).withArg("by", Objects.toString(by, ""));
            }

            @Override
            public @NonNull Microcopy heldNext(HeldSetting.@NonNull Held held) {
                return asleep ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_held_wakes")
                    : waits(held) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_waits")
                    .withArg("level", Objects.requireNonNull(held.said()))
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_held_next");
            }

            @Override
            public @NonNull Microcopy givingBack(@NonNull String taken) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of(asleep ? "card_speed_page_giving_back_wakes"
                    : "card_speed_page_giving_back").withArg("found", levelWords(taken));
            }

            @Override
            public @NonNull Microcopy again(int count, @NonNull Instant at) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_again").withArg("count", count)
                    .withArg("at", at);
            }
        };
        return HeldSetting.pageWords(words, speed.state().held(), chosen.choice().holds() != null, chosen.at(),
            chosen.by());
    }

    /**
     * @return the line under a server's temperatures of the cards a choice names that the minute no longer finds, null
     *         for none
     */
    public static @Nullable Microcopy goneWords(@NonNull List<Speed> speeds) {
        List<Microcopy> said = new ArrayList<>();
        for (Speed speed : speeds) {
            if (speed.state().gone() != null) {
                if (!said.isEmpty()) {
                    said.add(Microcopy.literal(" "));
                }
                said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("card_speed_page_gone")
                    .withArg("ids", speed.state().card().ids()).withArg("address", speed.state().card().address())
                    .withArg("since", Objects.requireNonNull(speed.state().gone())));
            }
        }
        return said.isEmpty() ? null : Microcopy.concat(said);
    }

    /** @return what server_set says after it switched a card's speed: each card's line as it is now; null for none */
    public static @Nullable Microcopy saidAfterSwitch(@NonNull Row server, @NonNull Collection<String> changed) {
        if (!changed.contains(SPEED)) {
            return null;
        }
        List<Microcopy> said = new ArrayList<>();
        for (Speed speed : of(server)) {
            if (!said.isEmpty()) {
                said.add(Microcopy.literal(" "));
            }
            said.add(speed.readWords());
        }
        return said.isEmpty() ? null : Microcopy.concat(said);
    }

    /** The read lines of servers' graphics cards' speeds: one line each of every card, as their machine keeps them. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            List<Microcopy> said = new ArrayList<>();
            for (Speed speed : of(server, all)) {
                if (!said.isEmpty()) {
                    said.add(Microcopy.literal(" "));
                }
                said.add(speed.readWords());
            }
            return ServerMachines.line(READ_SPEED, access, said.isEmpty() ? null : Microcopy.concat(said));
        });
    }
}
