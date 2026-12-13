package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cms.ServerScreenLinks;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.KeyedRegistry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE home of what a server's own screen shows: the operator's choice ({@link HostModel#SCREEN}, spelled by
 * {@link #KINDS}), what the server's helper says it shows and what displays it has (its {@code screen-read} arm, asked by
 * the heartbeat), an outside address asked every minute from the server itself, and the helper's
 * {@code screen-show} arm that makes the screen show what is chosen.
 *
 * AIDEV-NOTE: the choice is the DESIRED state, never what shows: a choice whose programs are missing, or made while an
 * app has the screen's card whole ({@link HostDevices#screenTaken}), is kept and shown once it can be (the minute's
 * task applies it again after a fresh read), and the read says what shows. While an app has the card no helper arm
 * that shows or asks is called at all. A page's address (a screen link's, a credential) is made only in {@link #apply},
 * where it reaches the helper on its stdin at once (ServerScreenLinks); an apply while its link lives gives none and
 * the helper opens the one it keeps.
 *
 * AIDEV-NOTE: a screen is the MACHINE's (ServerMachines), never a record's: Lambik's Docker and Incus records read one
 * display through one helper, and each kept a choice of its own, so the minute's task showed one record's choice and
 * then the other's as each read arrived (2026-12-09). The machine's choice, chooser, read, apply and ask are KEPT on
 * ONE record ({@link Machine#keeper}), the one holding the most recently chosen choice other than the console (an
 * install from before keeps showing what it showed), else the machine's first; they are READ AND DRIVEN through the
 * first record not quarantined whose shell runs on the machine ({@link Machine#through}), so a quarantined record
 * never stops its machine's screen. A machine no shell of this controller reaches (an Incus daemon over https alone)
 * has no screen here at all: no read is shown, a choice stored on it is ignored, and none is taken. Every public read
 * here takes any record of the machine and answers for the machine, and a choice through any record clears the
 * others'.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerScreens {

    /** THE vocabulary of what a screen shows, by token; filled by ScreenShowsKinds. */
    public static final KeyedRegistry<String, ScreenShows> KINDS =
        KeyedRegistry.autoLoaded(HohenheimIds.id("screen_shows"));

    /** The token of the screen's console, what every server shows until someone chooses. */
    public static final String CONSOLE = "console";

    /** The read line saying a server's display and what it shows. */
    public static final String READ_LINE = "screen";

    /** The read line saying a screen's rows and brightness, where it has more than one row that shows always. */
    public static final String PROGRAMME_LINE = "screen_programme";

    /** The keys of the helper's read, the address's last ask and the last apply on the server's row. */
    static final String READ_KEY = "screen";
    static final String ASK_KEY = "screen_ask";
    static final String APPLY_KEY = "screen_apply";

    /**
     * The key of the last brightness written: its percent and the boot of the machine it was written in, or the
     * helper's words where it refused.
     */
    static final String BRIGHT_KEY = "screen_bright";

    /**
     * The key of the machine's programme (ScreenProgramme#document) on the record its screen is kept on: its rows,
     * hours, minutes and brightness, beside the old single choice in {@link HostModel#SCREEN}.
     *
     * AIDEV-NOTE: ROLLBACK. The column always holds a valid old spelling (ScreenProgramme#singleChoice) an older
     * build reads and shows; the programme lives here, where an older build neither reads nor rewrites it (every
     * write of the capabilities merges by key). The document names the spelling it was written beside: a column that
     * no longer says it was chosen by an older build meanwhile, and that choice wins (programmeOn).
     */
    static final String PROGRAMME_KEY = "screen_programme";

    /**
     * The helper whose unit's files follow the screen page's answer by themselves (screen-show's {@code glass} file):
     * they ask again at the edge it names, switch the screen off while it says dark and show an outside address in a
     * browser of its own; a programme that takes turns is shown again once on an older unit.
     */
    public static final int GLASS_SINCE = 32;

    /** The key of who chose what the screen shows: the account a later apply makes the page's link as. */
    static final String CHOSEN_KEY = "screen_chosen";

    /** How long one apply may take: the unit's start asks Hohenheim first, up to 20 seconds, then starts a browser. */
    private static final long SHOW_SECONDS = 90;

    /** How long the ask of an outside address may take. */
    private static final long ASK_SECONDS = 30;

    private static final char SEPARATOR = ':';

    private static final KeyedLocks<String> SELECTIONS = new KeyedLocks<>();
    private static final Map<Selection, Object> LATEST_ASK = new ConcurrentHashMap<>();

    private ServerScreens() {
    }

    /**
     * What an operator chose.
     *
     * @param shows its kind
     * @param value its value, null for a kind that takes none
     */
    public record Chosen(@NonNull ScreenShows shows, @Nullable String value) {

        /** @return its stored spelling, null for the console */
        public @Nullable String spelled() {
            if (CONSOLE.equals(this.shows.token())) {
                return null;
            }
            return this.value == null || this.value.isEmpty() ? this.shows.token()
                : this.shows.token() + SEPARATOR + this.value;
        }

        /** @return what it shows, in words */
        public @NonNull Microcopy words(@NonNull String server) {
            return this.shows.words(server, this.value);
        }
    }

    /**
     * One display connector of a server as its helper read it.
     *
     * @param connector the kernel's name without its card ({@code eDP-1}, {@code HDMI-A-1}, {@code Virtual-1})
     * @param mode      the first mode it offers ({@code 5120x2880}), the size it draws at; null for none
     */
    public record Display(@NonNull String connector, boolean connected, @Nullable String mode) {

        /** @return the display in words: "Built-in display, 5120 x 2880", "Display on HDMI-A-1" */
        public @NonNull Microcopy words() {
            String kind = this.connector.toLowerCase(Locale.ROOT);
            String size = this.mode == null ? "" : this.mode.replace("x", " x ");
            String key = kind.startsWith("edp") || kind.startsWith("lvds") || kind.startsWith("dsi")
                ? "screen_display_built_in" : kind.startsWith("virtual") ? "screen_display_virtual" : "screen_display_on";
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(key).withArg("connector", this.connector)
                .withArg("size", size).withArg("sized", this.mode == null ? "no" : "yes");
        }
    }

    /**
     * What a server's helper said of its screen.
     *
     * @param displays    its connectors
     * @param shows       the helper's word for what shows: console, page or nothing
     * @param unit        whether the unit drawing on it runs: systemd's word (active, inactive, activating, failed)
     * @param readAt      when
     * @param graphicsOff whether its kernel was started with its graphics driver switched off ({@code nomodeset}); null
     *                    where its helper did not say (one older than version 31 of the helper)
     * @param backlight   the backlight of the display it draws on; null where its helper did not say (older than 32)
     * @param boot        the machine's boot id, which changes with every start of it; null where not said
     * @param glass       the version of the helper whose files its screen's unit runs with, 0 for none said: one
     *                    older than 32 opens no second tab and switches nothing off by itself (ScreenProgramme#turns)
     */
    public record Read(@NonNull List<Display> displays, @NonNull String shows, @NonNull String unit,
                       @Nullable Instant readAt, @Nullable Boolean graphicsOff, @NonNull List<String> undriven,
                       @Nullable Backlight backlight, @Nullable String boot, int glass) {

        /** @return the first connected display, null when none is connected */
        public @Nullable Display connected() {
            for (Display display : this.displays) {
                if (display.connected()) {
                    return display;
                }
            }
            return null;
        }

        /** @return whether the screen shows what the helper's word says, its unit running where one draws */
        public boolean showing(ScreenShows.@NonNull Helper helper) {
            return this.shows.equals(helper.word()) && (helper == ScreenShows.Helper.CONSOLE
                || "active".equals(this.unit));
        }

        /**
         * @return why no display can be drawn on, the machine named: its graphics driver switched off at its start, a
         *         graphics card no driver drives, else that none is connected (all an older helper's read can say)
         */
        @NonNull Microcopy noDisplay(@NonNull String server) {
            String key = Boolean.TRUE.equals(this.graphicsOff) ? "screen_graphics_off"
                : !this.undriven.isEmpty() ? "screen_card_undriven" : "screen_no_display";
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(key).withArg("server", server);
        }
    }

    /**
     * The backlight of the display a machine's screen draws on, as its helper read it (since helper 32).
     *
     * @param device  the kernel's name of it ({@code gmux_backlight}, {@code intel_backlight}), null where the display
     *                cannot be dimmed from Linux
     * @param percent its level now, in percent of its maximum; null where it cannot be dimmed
     */
    public record Backlight(@Nullable String device, @Nullable Integer percent) {

        /** @return whether the display can be dimmed from Linux */
        public boolean dimmable() {
            return this.device != null && this.percent != null;
        }
    }

    /**
     * The records of one machine, which share its one screen.
     *
     * @param keeper  the record the screen's choice, chooser, read, apply and ask are kept on: the one holding the most
     *                recently chosen choice other than the console, else the machine's first
     * @param records every record of the machine, by id
     * @param name    the machine's name as a person knows it (ServerMachines#nameOf)
     */
    public record Machine(@NonNull Row keeper, @NonNull List<Row> records, @NonNull String name) {

        /** @return whether the screen is kept on that record */
        public boolean keeps(@NonNull Row server) {
            return Objects.equals(this.keeper.get(HostModel.ID), server.get(HostModel.ID));
        }

        /** @return whether any record's shell runs on the machine itself, without which it has no screen here */
        public boolean reachable() {
            return this.records.stream().anyMatch(ServerMachines::reachesItself);
        }

        /**
         * @return the record the screen is read and driven through (ServerMachines#shellRecord), its helper the one
         *         judged; null where no record not quarantined has a shell on the machine
         */
        public @Nullable Row through() {
            return ServerMachines.shellRecord(this.records);
        }

        /** @return whether the screen is read and driven through that record */
        public boolean readsThrough(@NonNull Row server) {
            Row through = this.through();
            return through != null && Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID));
        }

        /** @return the shell on the machine itself through {@link #through}, null where there is none */
        public @Nullable HostShell shell() {
            Row through = this.through();
            return through == null ? null : HostShell.forHost(through);
        }

        /** @return whether an app has the screen's card whole now, by any record's reading (HostDevices#screenTaken) */
        public boolean taken() {
            return HostDevices.screenTaken(this.records);
        }
    }

    /** What was said once in the log of each machine: its two choices, or a choice no shell can show. */
    private static final Set<String> SAID = ConcurrentHashMap.newKeySet();

    /** What an outside address answered when it was last asked from the server. */
    public enum Answer {

        /** A page: the browser opens it itself. */
        PAGE,

        /** A video: Hohenheim's page plays it in a loop, silent. */
        VIDEO,

        /** Nothing: it did not answer, or answered a failure. */
        NONE;

        private boolean answered() {
            return switch (this) {
                case PAGE, VIDEO -> true;
                case NONE -> false;
            };
        }
    }

    /**
     * The last ask of the chosen outside address.
     *
     * @param address    the address asked, null when none was asked
     * @param answer     what it answered, null when never asked
     * @param askedAt    when it was last asked
     * @param answeredAt when it last answered with a page or a video
     */
    public record Asked(@Nullable String address, @Nullable Answer answer, @Nullable Instant askedAt,
                        @Nullable Instant answeredAt) {

        static final Asked NEVER = new Asked(null, null, null, null);

        /** A probe of a different address says nothing about the one on the screen. */
        public @NonNull Asked forAddress(@Nullable String chosen) {
            return chosen != null && chosen.equals(this.address) ? this : NEVER;
        }
    }

    /**
     * The last apply of the choice through the helper.
     *
     * @param at      when it was tried
     * @param refused the helper's words when it was refused, null when it was done
     * @param unmade  why no page's link could be made for it, the helper not asked; null when none was needed or made
     */
    public record Applied(@Nullable Instant at, @Nullable String refused, @Nullable Unmade unmade) {
    }

    /** Why a page's link could not be made where a choice of a page was applied: one vocabulary, each with words. */
    public enum Unmade {

        /** Hohenheim knows no address it is reached at: no main address set, and no request to take one from. */
        NO_BASE,

        /** The account that chose the page is gone, or may no longer make the controller's links. */
        NO_ACCOUNT;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the member a token names, null for none or one this build does not know */
        static @Nullable Unmade ofToken(@Nullable Object token) {
            for (Unmade unmade : values()) {
                if (unmade.token().equals(token)) {
                    return unmade;
                }
            }
            return null;
        }

        /** @return why, the server named */
        public @NonNull Microcopy words(@NonNull String server) {
            return switch (this) {
                case NO_BASE -> HohenheimMicrocopy.VIOLATIONS.of("screen_no_base").withArg("server", server);
                case NO_ACCOUNT -> HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_no_chooser")
                    .withArg("server", server);
            };
        }
    }

    // -- the choice ----------------------------------------------------------------------------------------------------

    /** Declares one kind of what a screen shows; a repeat of the same kind is a no-op. */
    public static void declare(@NonNull ScreenShows shows) {
        KINDS.add(shows.token(), ServerScreens.class, shows);
    }

    /** @return the kinds in the order a choice offers them */
    public static @NonNull List<ScreenShows> kinds() {
        List<ScreenShows> kinds = new ArrayList<>();
        for (String token : KINDS.keys()) {
            kinds.add(Objects.requireNonNull(KINDS.get(token)));
        }
        return kinds;
    }

    /** @return the machine of a record, with every record of it and the one its screen is kept on; one query */
    public static @NonNull Machine machineOf(@NonNull Row server) {
        return machineOf(server, Models.get(HostModel.class).find().all());
    }

    /**
     * @param all every server record, as the caller read them once
     * @return the machine of a record, with every record of it and the one its screen is kept on; two records that
     *         each hold a choice other than the console are resolved to the most recently chosen, said once in the log
     */
    public static @NonNull Machine machineOf(@NonNull Row server, @NonNull Collection<Row> all) {
        List<Row> records = ServerMachines.recordsOf(server, all);
        String name = ServerMachines.nameOf(records);
        Row keeper = null;
        Instant newest = null;
        List<String> choices = new ArrayList<>();
        for (Row record : records) {
            String spelled = record.get(HostModel.SCREEN);
            boolean holds = spelled != null && !spelled.isBlank();
            if (!holds && stored(record, PROGRAMME_KEY) == null) {
                continue;
            }
            if (holds) {
                choices.add(record.get(HostModel.NAME) + "=" + spelled);
            }
            Instant at = HostPreflight.factMeasuredAt(record, CHOSEN_KEY);
            if (keeper == null || at != null && (newest == null || at.isAfter(newest))) {
                keeper = record;
                newest = at;
            }
        }
        if (keeper != null && choices.size() > 1 && SAID.add(String.join(",", choices))) {
            Blast.log("SCREEN: the records of", name, "chose", String.join(", ", choices), "- its screen shows the"
                + " most recently chosen, of", keeper.get(HostModel.NAME));
        }
        Machine machine = new Machine(keeper == null ? records.getFirst() : keeper, List.copyOf(records), name);
        if (keeper != null && !machine.reachable() && SAID.add("unreached:" + String.join(",", choices))) {
            Blast.log("SCREEN: no shell of this controller reaches", name, "itself; its stored choice",
                String.join(", ", choices), "is kept and not shown");
        }
        return machine;
    }

    /**
     * @return what the screen of the server's machine shows now by its programme: its console when nothing was
     *         chosen, no row applies now, or no shell reaches the machine (a choice stored there before is ignored);
     *         a row of a kind this build does not know is left out (fail closed)
     */
    public static @NonNull Chosen chosen(@NonNull Row server) {
        return showingOn(programmeFor(machineOf(server)), Now.instant()).chosen();
    }

    /** @return {@link #chosen(Row)}, the server records read once by the caller */
    public static @NonNull Chosen chosen(@NonNull Row server, @NonNull Collection<Row> all) {
        return showingOn(programmeFor(machineOf(server, all)), Now.instant()).chosen();
    }

    /** @return the programme of the screen of the server's machine; none where no shell reaches the machine */
    public static @NonNull ScreenProgramme programmeOf(@NonNull Row server) {
        return programmeFor(machineOf(server));
    }

    private static @NonNull ScreenProgramme programmeFor(@NonNull Machine machine) {
        return machine.reachable() ? programmeOn(machine.keeper()) : ScreenProgramme.NONE;
    }

    /**
     * @return the programme the record itself holds: its document where it has one, else its old single choice as the
     *         list of one row always. A row of a kind this build does not know is kept as one that cannot be read; a
     *         list of none it can read shows what the column says beside them; a column an older build changed after
     *         the document was written wins, its choice the list of one row, said once in the log.
     */
    static @NonNull ScreenProgramme programmeOn(@NonNull Row record) {
        String spelled = record.get(HostModel.SCREEN);
        String column = spelled == null || spelled.isBlank() ? null : spelled;
        Map<?, ?> document = stored(record, PROGRAMME_KEY);
        if (document == null) {
            return ScreenProgramme.ofChoice(column);
        }
        ScreenProgramme stored = ScreenProgramme.read(document);
        if (!Objects.equals(column, ScreenProgramme.spelledIn(document))) {
            if (SAID.add("rolled:" + record.get(HostModel.ID) + ":" + column)) {
                Blast.log("SCREEN:", record.get(HostModel.NAME), "shows", column == null ? CONSOLE : column,
                    "chosen by an older build; its list of", stored.rows().size(), "rows is replaced by that choice");
            }
            ScreenProgramme chosen = ScreenProgramme.ofChoice(column);
            return new ScreenProgramme(chosen.rows(), stored.brightness(), stored.brightnessHours());
        }
        List<?> listed = document.get("rows") instanceof List<?> entries ? entries : List.of();
        List<ScreenProgramme.Row> rows = new ArrayList<>();
        for (int index = 0; index < stored.rows().size(); index++) {
            ScreenProgramme.Row row = stored.rows().get(index);
            Chosen chosen = row.readable() ? choiceOf(row.shows()) : null;
            rows.add(row.readable() && (chosen == null || CONSOLE.equals(chosen.shows().token()))
                ? ScreenProgramme.Row.unreadable(Objects.requireNonNull(listed.get(index))) : row);
        }
        if (!rows.isEmpty() && rows.stream().noneMatch(ScreenProgramme.Row::readable) && column != null) {
            // AIDEV-NOTE: nothing it can read never leaves the screen to its console by itself: the old single
            // choice shows, listed as a row of its own beside those that cannot be read.
            rows.add(new ScreenProgramme.Row(column, null, ScreenProgramme.DEFAULT_MINUTES));
        }
        return new ScreenProgramme(rows, stored.brightness(), stored.brightnessHours());
    }

    /** @return the choice a stored spelling names ({@code token} or {@code token:value}), null for an unknown kind */
    public static @Nullable Chosen choiceOf(@NonNull String spelled) {
        int at = spelled.indexOf(SEPARATOR);
        ScreenShows shows = KINDS.get(at < 0 ? spelled : spelled.substring(0, at));
        return shows == null ? null : new Chosen(shows, at < 0 ? null : spelled.substring(at + 1));
    }

    /** @return the console, what a screen shows where no row applies */
    public static @NonNull Chosen console() {
        return new Chosen(Objects.requireNonNull(KINDS.get(CONSOLE), "the console is a kind of what shows"), null);
    }

    /**
     * What a screen's programme shows at a moment (ScreenProgramme#turnAt, by the office clock).
     *
     * @param chosen    the row's choice, the console for none
     * @param turn      the turn, with when it ends and what follows it
     * @param programme the programme it was read from
     */
    public record Showing(@NonNull Chosen chosen, ScreenProgramme.@NonNull Turn turn,
                          @NonNull ScreenProgramme programme) {

        /** @return what follows it, the console for none */
        public @NonNull Chosen next() {
            return this.turn.next() < 0 ? console()
                : Objects.requireNonNull(choiceOf(this.programme.rows().get(this.turn.next()).shows()));
        }

        /**
         * @return what the helper is asked to show for the programme now: the console where no row applies; a
         *         programme that cannot change by the clock its one row's word, as before there were rows; one whose
         *         rows all show nothing, nothing; any other a page, whose screen's page draws each row in turn and
         *         has its "nothing" switched off by the unit itself (the screen page's answer)
         */
        public ScreenShows.@NonNull Helper helper() {
            ScreenShows.Helper now = this.chosen.shows().helper();
            if (now == ScreenShows.Helper.CONSOLE || !this.programme.turns()) {
                return now;
            }
            for (ScreenProgramme.Row row : this.programme.readableRows()) {
                Chosen each = Objects.requireNonNull(choiceOf(row.shows()));
                if (each.shows().helper() != ScreenShows.Helper.NOTHING) {
                    return ScreenShows.Helper.PAGE;
                }
            }
            return ScreenShows.Helper.NOTHING;
        }
    }

    /** @return what the screen of the server's machine shows now, with its turn */
    public static @NonNull Showing showingOf(@NonNull Row server) {
        return showingOn(programmeOf(server), Now.instant());
    }

    /** @return what a programme shows at that moment */
    public static @NonNull Showing showingOn(@NonNull ScreenProgramme programme, @NonNull Instant at) {
        ScreenProgramme.Turn turn = programme.turnAt(at, OfficeZone.office());
        Chosen chosen = turn.row() < 0 ? console()
            : Objects.requireNonNull(choiceOf(programme.rows().get(turn.row()).shows()));
        return new Showing(chosen, turn, programme);
    }

    /** @return what the record itself shows now, the console for nothing or a kind this build does not know */
    private static @NonNull Chosen chosenOn(@NonNull Row record) {
        return showingOn(programmeOn(record), Now.instant()).chosen();
    }

    /**
     * @return what a tool's text names after a kind's own word and the stored separator ("mochi dark" of
     *         "itself:mochi dark"), null when the text does not start so
     */
    public static @Nullable String valueNamed(@NonNull ScreenShows shows, @NonNull String text) {
        String prefix = shows.token() + SEPARATOR;
        return text.startsWith(prefix) ? text.substring(prefix.length()) : null;
    }

    /**
     * @return the choice a tool's text names: a kind's own word, a code or an address one kind takes; null for none
     */
    public static @Nullable Chosen parse(@NonNull String text, @NonNull AccessContext caller) {
        String given = text.strip();
        for (ScreenShows shows : kinds()) {
            String value = shows.takes(given, caller);
            if (value != null) {
                return new Chosen(shows, value.isEmpty() ? null : value);
            }
        }
        return null;
    }

    /**
     * Stores the choice for the server's machine as what its screen shows always, its rows before it replaced by that
     * one (none for the console) and its brightness kept; see {@link #store(Row, ScreenProgramme, UUID)}.
     */
    public static @NonNull Row store(@NonNull Row server, @NonNull Chosen chosen, @Nullable UUID by) {
        return store(server, programmeOf(server).showingAlways(chosen.spelled()), by);
    }

    /**
     * Stores the programme for the server's machine, with the account that chose it, on the record its screen is kept
     * on; every other record of the machine that held one holds none after it.
     *
     * @param by the account a later apply makes a page's link as, null for a chooser that is no account
     * @return the record the machine's screen is kept on after it
     */
    public static @NonNull Row store(@NonNull Row server, @NonNull ScreenProgramme programme, @Nullable UUID by) {
        try (KeyedLocks.Held held = SELECTIONS.hold(ServerMachines.keyOf(server))) {
            return storeSelection(server, machineOf(server), programme, by);
        }
    }

    private static @NonNull Row storeSelection(@NonNull Row server, @NonNull Machine machine,
                                               @NonNull ScreenProgramme programme, @Nullable UUID by) {
        HostModel servers = Models.get(HostModel.class);
        boolean readable = programme.rows().isEmpty() || programme.rows().stream()
            .anyMatch(ScreenProgramme.Row::readable);
        // A list of nothing this build reads keeps the old single choice it showed (programmeOn).
        String spelled = readable ? programme.singleChoice()
            : machine.keeper().get(HostModel.SCREEN);
        for (Row record : machine.records()) {
            boolean keeps = machine.keeps(record);
            if (!keeps && record.get(HostModel.SCREEN) == null && stored(record, PROGRAMME_KEY) == null) {
                continue;
            }
            Row fresh = Objects.requireNonNull(servers.findById(record.get(HostModel.ID)),
                "a server chosen for is stored");
            fresh.set(HostModel.SCREEN, keeps ? spelled : null);
            Map<String, Object> keyed = new LinkedHashMap<>();
            keyed.put(ASK_KEY, null);
            keyed.put(PROGRAMME_KEY, keeps && !ScreenProgramme.NONE.equals(programme)
                ? programme.document(spelled) : null);
            if (keeps) {
                Map<String, Object> kept = new LinkedHashMap<>();
                kept.put("by", by == null ? null : by.toString());
                keyed.put(CHOSEN_KEY, kept);
            }
            Instant at = Now.instant();
            Instant previous = HostPreflight.factMeasuredAt(fresh, CHOSEN_KEY);
            // Even two choices in one clock tick must have distinct versions.
            HostPreflight.recordKeyed(fresh, keyed, previous != null && !at.isAfter(previous)
                ? previous.plusNanos(1) : at);
            servers.save(fresh);
            if (Objects.equals(record.get(HostModel.ID), server.get(HostModel.ID))) {
                server.set(HostModel.SCREEN, fresh.get(HostModel.SCREEN));
                server.set(HostModel.CAPABILITIES, fresh.get(HostModel.CAPABILITIES));
            }
        }
        return machineOf(server).keeper();
    }

    /** A brightness edit owns neither the rollback column nor the account and time of the content choice. */
    public static @NonNull Row storeBrightness(@NonNull Machine machine, @NonNull ScreenProgramme programme) {
        HostModel servers = Models.get(HostModel.class);
        Row keeper = Objects.requireNonNull(servers.findById(machine.keeper().get(HostModel.ID)));
        ScreenProgramme updated = new ScreenProgramme(programmeOn(keeper).rows(), programme.brightness(),
            programme.brightnessHours());
        Map<String, Object> keyed = new LinkedHashMap<>();
        keyed.put(PROGRAMME_KEY, ScreenProgramme.NONE.equals(updated) ? null
            : updated.document(keeper.get(HostModel.SCREEN)));
        HostPreflight.recordKeyed(keeper, keyed, Now.instant());
        servers.save(keeper);
        return keeper;
    }

    /** @return the account that chose what the screen of the server's machine shows, null when none was kept */
    public static @Nullable UUID chosenBy(@NonNull Row server) {
        Map<?, ?> kept = stored(machineOf(server).keeper(), CHOSEN_KEY);
        try {
            return kept != null && kept.get("by") instanceof String by ? UUID.fromString(by) : null;
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    // -- the helper's read ---------------------------------------------------------------------------------------------

    /**
     * Asks the helper of the server's machine what its screen shows and which displays it has, and keeps the answer
     * on the record the screen is kept on, once per machine: when the record given is the one its screen is read
     * through ({@link Machine#through}), any other record of it passing. A helper older than the arm, a server that
     * does not answer, or a machine no shell reaches keeps what it had. Never throws: a heartbeat goes on.
     */
    public static void observe(@NonNull Row server) {
        Machine machine = machineOf(server);
        if (machine.readsThrough(server)) {
            observeOn(machine);
        }
    }

    /** {@link #observe} through the machine's own shell, kept on the record its screen is kept on. */
    private static void observeOn(@NonNull Machine machine) {
        Row keeper = machine.keeper();
        try {
            HostShell shell = machine.shell();
            if (shell == null) {
                return;
            }
            HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.SCREEN));
            if (!result.ok()) {
                return;
            }
            Read read = readFrom(result.text(), Now.instant());
            Row fresh = read == null ? null : Models.get(HostModel.class).findById(keeper.get(HostModel.ID));
            if (fresh != null) {
                HostPreflight.recordKeyed(fresh, Map.of(READ_KEY, toMap(read)), Objects.requireNonNull(read.readAt()));
                Models.get(HostModel.class).save(fresh);
            }
        } catch (RuntimeException unread) {
            Blast.log("SCREEN:", keeper.get(HostModel.NAME), "not read -", unread.getMessage());
        }
    }

    /**
     * @return the helper's screen read in its own words, as {@code screen-read} prints it; null for an answer of none
     */
    static @Nullable Read readFrom(@NonNull String said, @Nullable Instant at) {
        List<Display> displays = new ArrayList<>();
        String shows = null;
        String unit = "inactive";
        Boolean graphicsOff = null;
        List<String> undriven = new ArrayList<>();
        Backlight backlight = null;
        String boot = null;
        int glass = 0;
        for (String line : said.split("\n")) {
            String[] words = line.trim().split(" ");
            if (words.length == 4 && "display".equals(words[0])) {
                displays.add(new Display(words[1].replaceFirst("^card[0-9]+-", ""), "connected".equals(words[2]),
                    "-".equals(words[3]) ? null : words[3]));
            } else if (words.length == 2 && "shows".equals(words[0])) {
                shows = words[1];
            } else if (words.length == 2 && "unit".equals(words[0])) {
                unit = words[1];
            } else if (words.length == 2 && "graphics".equals(words[0])) {
                graphicsOff = "off".equals(words[1]);
            } else if (words.length == 2 && "undriven".equals(words[0])) {
                undriven.add(words[1]);
            } else if (words.length == 2 && "backlight".equals(words[0]) && "none".equals(words[1])) {
                backlight = new Backlight(null, null);
            } else if (words.length == 3 && "backlight".equals(words[0])) {
                Integer percent = RawValues.parsedInt(words[2]);
                backlight = new Backlight(percent == null ? null : words[1], percent);
            } else if (words.length == 2 && "boot".equals(words[0])) {
                boot = words[1];
            } else if (words.length == 2 && "glass".equals(words[0])) {
                Integer version = RawValues.parsedInt(words[1]);
                glass = version == null ? 0 : version;
            }
        }
        return shows == null ? null : new Read(List.copyOf(displays), shows, unit, at, graphicsOff,
            List.copyOf(undriven), backlight, boot, glass);
    }

    /**
     * @return the screen of the server's machine as its helper last said it, null when it never did or no shell
     *         reaches the machine (a read kept from before is not shown)
     */
    public static @Nullable Read readOf(@NonNull Row server) {
        Machine machine = machineOf(server);
        return machine.reachable() ? readOn(machine.keeper()) : null;
    }

    private static @Nullable Read readOn(@NonNull Row keeper) {
        Map<?, ?> kept = stored(keeper, READ_KEY);
        if (kept == null) {
            return null;
        }
        List<Display> displays = new ArrayList<>();
        if (kept.get("displays") instanceof List<?> listed) {
            for (Object each : listed) {
                if (each instanceof Map<?, ?> display && display.get("connector") instanceof String connector) {
                    displays.add(new Display(connector, Boolean.TRUE.equals(display.get("connected")),
                        display.get("mode") instanceof String mode ? mode : null));
                }
            }
        }
        List<String> undriven = new ArrayList<>();
        if (kept.get("undriven") instanceof List<?> cards) {
            cards.forEach(card -> undriven.add(String.valueOf(card)));
        }
        Backlight backlight = kept.get("backlight") instanceof Map<?, ?> light
            ? new Backlight(light.get("device") instanceof String device ? device : null,
                light.get("percent") instanceof Number percent ? percent.intValue() : null)
            : null;
        return new Read(List.copyOf(displays), Objects.toString(kept.get("shows"), CONSOLE),
            Objects.toString(kept.get("unit"), "inactive"), HostPreflight.factMeasuredAt(keeper, READ_KEY),
            kept.get("graphics_off") instanceof Boolean off ? off : null, List.copyOf(undriven), backlight,
            kept.get("boot") instanceof String boot ? boot : null,
            kept.get("glass") instanceof Number glass ? glass.intValue() : 0);
    }

    private static @NonNull Map<String, Object> toMap(@NonNull Read read) {
        List<Map<String, Object>> displays = new ArrayList<>();
        for (Display display : read.displays()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("connector", display.connector());
            map.put("connected", display.connected());
            map.put("mode", display.mode());
            displays.add(map);
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("displays", displays);
        kept.put("shows", read.shows());
        kept.put("unit", read.unit());
        kept.put("graphics_off", read.graphicsOff());
        kept.put("undriven", read.undriven());
        if (read.backlight() != null) {
            Map<String, Object> light = new LinkedHashMap<>();
            light.put("device", read.backlight().device());
            light.put("percent", read.backlight().percent());
            kept.put("backlight", light);
        }
        kept.put("boot", read.boot());
        kept.put("glass", read.glass());
        return kept;
    }

    /** @return the outcome of the new choice, including one superseded while its address was being checked */
    public static @NonNull Microcopy apply(@NonNull Row server, @NonNull ScreenProgramme programme,
                                           @NonNull AccessContext caller, @Nullable UUID by) {
        Row kept;
        Selection selection;
        boolean restart;
        try (KeyedLocks.Held held = SELECTIONS.hold(ServerMachines.keyOf(server))) {
            Row fresh = Objects.requireNonNull(Models.get(HostModel.class).findById(server.get(HostModel.ID)));
            Machine machine = machineOf(fresh);
            Row keeper = machine.keeper();
            Instant now = Now.instant();
            Showing before = showingOn(programmeFor(machine), now);
            ScreenShows.Helper helper = showingOn(programme, now).helper();
            Read read = readOn(keeper);
            boolean inPlace = read != null && read.showing(helper) && before.helper() == helper
                && (helper == ScreenShows.Helper.PAGE ? ServerScreenLinks.live(keeper)
                    && (!programme.turns() || read.glass() >= GLASS_SINCE) : programme.turns());
            // Only a browser that left the screen page entirely needs restarting to follow another page.
            boolean outside = !before.programme().turns() && askedOn(keeper)
                .forAddress(addressOf(before.chosen())).answer() == Answer.PAGE;
            restart = !inPlace || outside;
            if (programme.readableRows().stream().noneMatch(row ->
                    Objects.requireNonNull(choiceOf(row.shows())).shows().helper() == ScreenShows.Helper.PAGE)) {
                ServerScreenLinks.end(keeper, caller);
            }
            kept = storeSelection(server, machine, programme, by);
            selection = new Selection(kept);
        }
        askNowOn(kept, selection);
        return finishChoice(selection, restart);
    }

    private static @NonNull Microcopy finishChoice(@NonNull Selection selection, boolean restart) {
        Chosen expected = selection.chosen();
        try (KeyedLocks.Held held = SELECTIONS.hold(selection.machine())) {
            Machine current = selection.current();
            if (current == null) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_superseded");
            }
            String name = current.name();
            Microcopy shows = expected.words(name);
            if (current.taken()) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_saved_held").withArg("server", name)
                    .withArg("shows", shows);
            }
            Microcopy unconfirmed = HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_unconfirmed").withArg("server", name);
            HostShell shell = current.shell();
            if (shell == null) {
                return unconfirmed;
            }
            if (restart) {
                List<ServerProgram> needed = ProgramUses.SERVER_SCREEN.neededOn(current.keeper());
                Map<String, Boolean> present = ServerProgramCheck.ask(shell, needed);
                var missing = needed.stream().map(ServerProgram::command)
                    .filter(command -> Boolean.FALSE.equals(present.get(command))).map(Microcopy::literal).toList();
                if (!missing.isEmpty()) {
                    return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_programs").withArg("server", name)
                        .withArg("shows", shows).withArg("programs", Microcopy.list(missing))
                        .withArg("action", ServerPrograms.INSTALL_ACTION);
                }
                Microcopy refused = applyOn(current, shell);
                if (refused != null) {
                    return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_helper").withArg("server", name)
                        .withArg("shows", shows).withArg("said", refused);
                }
            }
            String address = addressOf(expected);
            if (address != null) {
                Answer answer = askedOn(current.keeper()).forAddress(address).answer();
                if (answer == null || !answer.answered()) {
                    return unconfirmed;
                }
            }
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
                .withArg("shows", shows);
        }
    }

    /** Capture the choice before a shell call, since even the caller's row can change while it waits. */
    private record Selection(@NonNull String machine, int keeper, @Nullable Instant version, @NonNull Chosen chosen) {

        Selection(@NonNull Row row) {
            this(ServerMachines.keyOf(row), row.get(HostModel.ID), HostPreflight.factMeasuredAt(row, CHOSEN_KEY),
                chosenOn(row));
        }

        /** @return the machine under its selection lock, unless another choice or programme turn superseded this one */
        @Nullable Machine current() {
            Row fresh = Models.get(HostModel.class).findById(this.keeper);
            if (fresh == null || !equals(new Selection(fresh))) {
                return null;
            }
            Machine current = machineOf(fresh);
            return current.keeps(fresh) ? current : null;
        }
    }

    /** The caller holds the machine's selection lock and has confirmed the helper can drive its screen. */
    private static @Nullable Microcopy applyOn(@NonNull Machine machine, @NonNull HostShell shell) {
        Row keeper = machine.keeper();
        String name = machine.name();
        ScreenShows.Helper helper = showingOn(programmeOn(keeper), Now.instant()).helper();
        ServerScreenLinks.Made made = helper == ScreenShows.Helper.PAGE && !ServerScreenLinks.live(keeper)
            ? ServerScreenLinks.make(keeper) : null;
        if (made != null && made.unmade() != null) {
            keepApplied(keeper, null, made.unmade());
            return made.unmade().words(name);
        }
        String address = made == null ? null : made.address();
        HostShell.Result result = shell.runGiving(PrivilegedHelper.throughHelper(shell,
            PrivilegedHelper.Verb.SCREEN_SHOW, helper.word()), address == null ? "" : address + "\n", SHOW_SECONDS);
        String refused = result.ok() ? null : PrivilegedHelper.saidBy(result.text());
        if (refused != null && made != null) {
            // The helper did not take the fresh address: its link ends, so the next apply makes and gives another.
            ServerScreenLinks.end(keeper, Objects.requireNonNull(made.maker()));
        }
        keepApplied(keeper, refused, null);
        observeOn(machine);
        return refused == null ? null : Microcopy.literal(refused);
    }

    private static void keepApplied(@NonNull Row server, @Nullable String refused, @Nullable Unmade unmade) {
        Row fresh = Models.get(HostModel.class).findById(server.get(HostModel.ID));
        if (fresh != null) {
            Map<String, Object> kept = new LinkedHashMap<>();
            kept.put("refused", refused);
            kept.put("unmade", unmade == null ? null : unmade.token());
            HostPreflight.recordKeyed(fresh, Map.of(APPLY_KEY, kept), Now.instant());
            Models.get(HostModel.class).save(fresh);
            server.set(HostModel.CAPABILITIES, fresh.get(HostModel.CAPABILITIES));
        }
    }

    /** @return the last apply of the choice for the server's machine, its time null when it was never applied */
    public static @NonNull Applied appliedOf(@NonNull Row server) {
        return appliedOn(machineOf(server).keeper());
    }

    private static @NonNull Applied appliedOn(@NonNull Row keeper) {
        Map<?, ?> kept = stored(keeper, APPLY_KEY);
        return new Applied(HostPreflight.factMeasuredAt(keeper, APPLY_KEY),
            kept == null || !(kept.get("refused") instanceof String refused) ? null : refused,
            kept == null ? null : Unmade.ofToken(kept.get("unmade")));
    }

    /**
     * Applies each machine's choice again where its screen does not show it, once a read newer than the last try says
     * so (after a restart of the server, once a missing program was installed and the heartbeat read it again, or once
     * an app gave the screen's card back); a machine whose card an app has is passed over, read from its rows alone.
     * Each machine is applied to once, through the record its screen is read through; one whose every record with a
     * shell on it is quarantined, or that no shell reaches, is passed over.
     *
     * @return how many machines were applied to
     */
    public static int applyWhereNotShown() {
        return applyWhereNotShown(Models.get(HostModel.class).find().all());
    }

    /** The shared sweep snapshot only nominates candidates; the locked read decides whether to restart. */
    public static int applyWhereNotShown(@NonNull Collection<Row> all) {
        int applied = 0;
        for (Row server : all) {
            Machine machine = machineOf(server, all);
            if (!machine.keeps(server) || !needsApply(machine)) {
                continue;
            }
            Selection selection = new Selection(server);
            try (KeyedLocks.Held held = SELECTIONS.hold(selection.machine())) {
                Machine current = selection.current();
                if (current != null && needsApply(current)) {
                    HostShell shell = current.shell();
                    if (shell != null) {
                        applyOn(current, shell);
                        applied++;
                    }
                }
            }
        }
        return applied;
    }

    private static boolean needsApply(@NonNull Machine machine) {
        Row keeper = machine.keeper();
        Read read = readOn(keeper);
        if (read == null || machine.taken() || machine.through() == null) {
            return false;
        }
        Showing showing = showingOn(programmeOn(keeper), Now.instant());
        Instant tried = appliedOn(keeper).at();
        return (!read.showing(showing.helper()) || owesGlass(showing, read))
            && (tried == null || read.readAt() != null && read.readAt().isAfter(tried));
    }

    /**
     * @return whether a page that takes turns runs on files older than the second tab and the switch-off it needs: once
     *         its helper says its boot (32 and later), its unit is written again by one apply
     */
    private static boolean owesGlass(@NonNull Showing showing, @NonNull Read read) {
        return showing.helper() == ScreenShows.Helper.PAGE && showing.programme().turns() && read.boot() != null
            && read.glass() < GLASS_SINCE;
    }

    // -- brightness ------------------------------------------------------------------------------------------------

    /**
     * Sets each machine's backlight to the brightness its programme holds now, once when it changes: at the edges of
     * its hours, after a restart of the machine (its boot id changed) and after a change by an operator. A programme
     * with no brightness, a display that cannot be dimmed, a helper older than its arm or an app holding the screen's
     * card is passed over: the backlight is never written then. Asked first in the minute's task, so an edge on the
     * minute reaches the backlight within seconds.
     * @return how many machines were set
     */
    public static int applyBrightness() {
        int set = 0;
        List<Row> all = Models.get(HostModel.class).find().all();
        for (Row server : all) {
            Machine machine = machineOf(server, all);
            if (machine.keeps(server) && brightenOn(machine, false).percent() != null) {
                set++;
            }
        }
        return set;
    }

    /** Only a successful helper write has a percentage; an intentional no-op has neither value. */
    public record BrightnessWrite(@Nullable Integer percent, @Nullable Microcopy deferred) {
        private static final BrightnessWrite SKIPPED = new BrightnessWrite(null, null);
    }

    /** @return what the helper actually applied, or why the saved brightness waits */
    public static @NonNull BrightnessWrite brighten(@NonNull Row server) {
        return brightenOn(machineOf(server), true);
    }

    /**
     * @return the brightness the programme holds now, null where no brightness was ever set (Hohenheim never writes
     *         the backlight then)
     *
     * AIDEV-NOTE: a row of nothing never touches the backlight (SP1d): it switches the display's outputs off alone, so a
     * rollback to a build that knows no brightness never finds a backlight switched off that it would not switch on,
     * and a backlight at its floor (Lambik's) goes no darker anyway.
     */
    static @Nullable Integer backlightWanted(@NonNull ScreenProgramme programme, @NonNull Instant at) {
        return programme.brightnessSet() ? programme.brightnessAt(LocalDateTime.ofInstant(at, OfficeZone.office()))
            : null;
    }

    /** @param again whether it is written even where the last write was of the same brightness in this boot */
    private static @NonNull BrightnessWrite brightenOn(@NonNull Machine machine, boolean again) {
        Row keeper = machine.keeper();
        Integer wanted = backlightWanted(programmeFor(machine), Now.instant());
        if (wanted == null) {
            return BrightnessWrite.SKIPPED;
        }
        if (machine.taken()) {
            return new BrightnessWrite(null, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_held"));
        }
        HostShell shell = machine.shell();
        Read read = readOn(keeper);
        if (shell == null || read == null || read.backlight() == null) {
            return new BrightnessWrite(null, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_unread"));
        }
        if (!read.backlight().dimmable()) {
            return new BrightnessWrite(null, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_not_dimmable")
                .withArg("server", machine.name()));
        }
        Map<?, ?> kept = stored(keeper, BRIGHT_KEY);
        if (!again && kept != null && Objects.equals(whole(kept.get("percent")), wanted)
                && Objects.equals(kept.get("boot"), read.boot())) {
            return BrightnessWrite.SKIPPED;
        }
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.SCREEN_BRIGHT,
            String.valueOf(wanted)), ASK_SECONDS);
        String said = result.ok() ? null : PrivilegedHelper.saidBy(result.text());
        if (said != null && SAID.add("bright:" + keeper.get(HostModel.ID) + ":" + said)) {
            Blast.log("SCREEN:", machine.name(), "brightness not set -", said);
        }
        Row fresh = Models.get(HostModel.class).findById(keeper.get(HostModel.ID));
        if (fresh != null) {
            Map<String, Object> bright = new LinkedHashMap<>();
            bright.put("percent", said == null ? wanted : null);
            bright.put("boot", read.boot());
            bright.put("refused", said);
            HostPreflight.recordKeyed(fresh, Map.of(BRIGHT_KEY, bright), Now.instant());
            Models.get(HostModel.class).save(fresh);
            keeper.set(HostModel.CAPABILITIES, fresh.get(HostModel.CAPABILITIES));
        }
        return said == null ? new BrightnessWrite(wanted, null)
            : new BrightnessWrite(null, brightnessDenied());
    }

    private static @NonNull Microcopy brightnessDenied() {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_denied");
    }

    /** @return the last refusal in the reader's language, null for none */
    public static @Nullable Microcopy brightnessRefused(@NonNull Row server) {
        Map<?, ?> kept = stored(machineOf(server).keeper(), BRIGHT_KEY);
        return kept != null && kept.get("refused") instanceof String ? brightnessDenied() : null;
    }

    private static @Nullable Integer whole(@Nullable Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    // -- an outside address ----------------------------------------------------------------------------------------

    /**
     * Asks every chosen outside address from its own machine, as a browser there would reach it, once per machine, and
     * keeps what it answered; a page that stopped answering while the browser showed it has the screen's page shown
     * again (the helper starts the browser on it), which then says so.
     *
     * @return how many addresses were asked
     */
    public static int askAddresses() {
        int asked = 0;
        List<Row> all = Models.get(HostModel.class).find().all();
        for (Row server : all) {
            Machine machine = machineOf(server, all);
            if (machine.keeps(server) && askNowOn(server, new Selection(server))) {
                asked++;
            }
        }
        return asked;
    }

    /**
     * Asks the outside address chosen for the server's machine now, from the machine itself, and keeps what it
     * answered; a page that stopped answering while the browser showed it has the screen's page shown again.
     *
     * @return whether an address was asked: false where none is chosen, or while an app has the screen's card (its
     *         screen shows no page then, and nothing is asked of the server for it)
     */
    public static boolean askNow(@NonNull Row server) {
        Row keeper = machineOf(server).keeper();
        return askNowOn(keeper, new Selection(keeper));
    }

    private static boolean askNowOn(@NonNull Row keeper, @NonNull Selection selection) {
        Chosen chosen = selection.chosen();
        String address = chosen.shows().helper() == ScreenShows.Helper.PAGE ? addressOf(chosen) : null;
        if (address == null) {
            return false;
        }
        // The newest start owns the answer, even if it finishes first or both started in one clock tick.
        Object ticket = new Object();
        HostShell shell;
        try (KeyedLocks.Held held = SELECTIONS.hold(selection.machine())) {
            Machine current = selection.current();
            if (current == null || current.taken() || (shell = current.shell()) == null) {
                return false;
            }
            LATEST_ASK.put(selection, ticket);
        }
        Answer answer;
        try {
            answer = ask(shell, address);
        } catch (RuntimeException | Error failure) {
            LATEST_ASK.remove(selection, ticket);
            throw failure;
        }
        try (KeyedLocks.Held held = SELECTIONS.hold(selection.machine())) {
            if (!LATEST_ASK.remove(selection, ticket)) {
                return true;
            }
            Machine current = selection.current();
            if (current == null || current.taken()) {
                return true;
            }
            Row fresh = current.keeper();
            Asked before = askedOn(fresh).forAddress(address);
            Instant now = Now.instant();
            Map<String, Object> kept = new LinkedHashMap<>();
            kept.put("address", address);
            kept.put("answer", answer.name());
            Instant answered = answer.answered() ? now : before.answeredAt();
            kept.put("answered_at", answered == null ? null : answered.toString());
            HostPreflight.recordKeyed(fresh, Map.of(ASK_KEY, kept), now);
            Models.get(HostModel.class).save(fresh);
            keeper.set(HostModel.CAPABILITIES, fresh.get(HostModel.CAPABILITIES));
            // A browser that left for the address itself (a screen that takes no turns) is started on the screen's
            // page anew; one taking turns shows the address in a tab of its own, which the page closes itself.
            if (before.answer() == Answer.PAGE && answer != Answer.PAGE
                    && !programmeOn(fresh).turns()) {
                HostShell through = current.shell();
                if (through != null) {
                    applyOn(current, through);
                }
            }
        }
        return true;
    }

    /** @return the outside address a choice names, null for a choice of none */
    public static @Nullable String addressOf(@NonNull Chosen chosen) {
        String value = chosen.value();
        return value != null && (value.startsWith("http://") || value.startsWith("https://")) ? value : null;
    }

    /** @return what the address answers the machine whose shell this is now: a page, a video or nothing */
    static @NonNull Answer ask(@NonNull HostShell shell, @NonNull String address) {
        HostShell.Result result = shell.run("curl -sS -L -o /dev/null --max-time 20 -w "
            + HostShell.quote("%{http_code} %{content_type}") + " -- " + HostShell.quote(address), ASK_SECONDS);
        String[] said = result.text().trim().split(" ", 2);
        Integer status = said.length == 0 ? null : RawValues.parsedInt(said[0]);
        if (!result.ok() || status == null || status < 200 || status >= 400) {
            return Answer.NONE;
        }
        return said.length == 2 && said[1].toLowerCase(Locale.ROOT).startsWith("video/") ? Answer.VIDEO : Answer.PAGE;
    }

    /** @return the last ask of the address chosen for the server's machine */
    public static @NonNull Asked askedOf(@NonNull Row server) {
        return askedOn(machineOf(server).keeper());
    }

    private static @NonNull Asked askedOn(@NonNull Row keeper) {
        Map<?, ?> kept = stored(keeper, ASK_KEY);
        if (kept == null) {
            return Asked.NEVER;
        }
        Answer answer = null;
        if (kept.get("answer") instanceof String word) {
            for (Answer each : Answer.values()) {
                if (each.name().equals(word)) {
                    answer = each;
                }
            }
        }
        Instant answered = null;
        if (kept.get("answered_at") instanceof String stamp) {
            try {
                answered = Instant.parse(stamp);
            } catch (RuntimeException unreadable) {
                // A stamp this build cannot read says nothing of when it answered.
            }
        }
        return new Asked(kept.get("address") instanceof String address ? address : null, answer,
            HostPreflight.factMeasuredAt(keeper, ASK_KEY), answered);
    }

    // -- words -----------------------------------------------------------------------------------------------------

    /**
     * Why the screen of the server's machine cannot be chosen now.
     *
     * @param taken whether an app has the screen's card now ({@link Machine#taken}): the read then sees no display,
     *              which is the app's, so the choice is kept for when the card is the server's again
     * @return why the screen cannot be chosen for now, in words, null when it can: no shell of the controller that
     *         reaches the machine itself, a helper older than the screen's arms (of the record the screen is driven
     *         through), or no display to draw on (as its helper last read it): none connected, the graphics driver
     *         switched off at the machine's start, or a graphics card no driver drives
     */
    public static @Nullable Microcopy notChoosable(@NonNull Row server, boolean taken) {
        Machine machine = machineOf(server);
        Microcopy unreached = unreached(machine);
        if (unreached != null) {
            return unreached;
        }
        Row through = machine.through();
        Microcopy older = PrivilegedHelperCheck.verbRefusal(through == null ? machine.keeper() : through,
            PrivilegedHelper.Verb.SCREEN_SHOW);
        if (older != null) {
            return older;
        }
        Read read = readOn(machine.keeper());
        return !taken && read != null && read.connected() == null ? read.noDisplay(machine.name()) : null;
    }

    /**
     * @return why a machine no shell of this controller reaches has no screen to choose for, null where one reaches it;
     *         the one sentence a choice on such a record is refused with, said nowhere else
     */
    public static @Nullable Microcopy unreached(@NonNull Machine machine) {
        return machine.reachable() ? null
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_no_shell").withArg("server", machine.name());
    }

    /**
     * @return why the backlight of the server's machine cannot be set, null where it can (or where its helper never
     *         read it): no shell reaches the machine, a helper older than its arm, or a display its helper read as one
     *         that cannot be dimmed from Linux
     */
    public static @Nullable Microcopy notDimmable(@NonNull Row server) {
        Machine machine = machineOf(server);
        Microcopy unreached = unreached(machine);
        if (unreached != null) {
            return unreached;
        }
        Row through = machine.through();
        Microcopy older = PrivilegedHelperCheck.verbRefusal(through == null ? machine.keeper() : through,
            PrivilegedHelper.Verb.SCREEN_BRIGHT);
        if (older != null) {
            return older;
        }
        Read read = readOn(machine.keeper());
        return read != null && read.backlight() != null && !read.backlight().dimmable()
            ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_not_dimmable").withArg("server", machine.name()) : null;
    }

    /** @return the display of the server's machine in words, null when its helper never read it or none is connected */
    public static @Nullable Microcopy displayWords(@NonNull Row server) {
        Read read = readOf(server);
        Display display = read == null ? null : read.connected();
        return display == null ? null : display.words();
    }

    /** @return whether an app has the screen's card of the server's machine whole now ({@link Machine#taken}) */
    public static boolean taken(@NonNull Row server) {
        return machineOf(server).taken();
    }

    /**
     * @return the apps of every record of the server's machine that have its screen's card whole now, by name
     *         ({@link HostDevices#screenTakenBy})
     */
    public static @NonNull List<String> takenBy(@NonNull Row server) {
        Machine machine = machineOf(server);
        return takenOn(machine, HostDevices.screenTakenBy(machine.records()));
    }

    private static @NonNull List<String> takenOn(@NonNull Machine machine, @NonNull Map<String, List<String>> taken) {
        return taken.getOrDefault(ServerMachines.keyOf(machine.keeper()), List.of());
    }

    /**
     * The read lines of servers' screens: one per server whose machine's helper read its screen, saying its display
     * and what it shows, that an app has its card (and what shows once it is the server's again), why no display can
     * be drawn on, or why a page chosen cannot be opened; one query, two more where any app has a screen's card.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> all = Models.get(HostModel.class).find().all();
        Map<String, List<String>> takenBy = HostDevices.screenTakenBy(all);
        for (Row server : all) {
            if (!ids.contains((Integer) server.get(HostModel.ID))) {
                continue;
            }
            Machine machine = machineOf(server, all);
            Row keeper = machine.keeper();
            Read read = machine.reachable() ? readOn(keeper) : null;
            if (read == null) {
                continue;
            }
            String name = machine.name();
            Display display = read.connected();
            Showing now = showingOn(programmeOn(keeper), Now.instant());
            Chosen chosen = now.chosen();
            List<String> apps = takenOn(machine, takenBy);
            boolean showing = read.showing(now.helper());
            Unmade unmade = showing ? null : appliedOn(keeper).unmade();
            Microcopy line = !apps.isEmpty()
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_held").withArg("server", name)
                    .withArg("app", Microcopy.list(apps.stream().map(Microcopy::literal).toList()))
                    .withArg("shows", chosen.words(name))
                : display == null
                ? read.noDisplay(name)
                : unmade != null
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_unmade").withArg("display", display.words())
                    .withArg("shows", chosen.words(name)).withArg("why", unmade.words(name))
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_line").withArg("display", display.words())
                    .withArg("shows", chosen.words(name)).withArg("showing", showing ? "yes" : "no");
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(new RecordReadLines.Line(READ_LINE, access.text(line)));
            Microcopy programme = programmeWords(now.programme(), name);
            if (programme != null) {
                said.add(new RecordReadLines.Line(PROGRAMME_LINE, access.text(programme)));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), List.copyOf(said));
        }
        return lines;
    }

    /**
     * @return a programme's rows and brightness in words, numbered as a tool names them, null for a programme of at
     *         most one row that shows always and no brightness (the read line before there were rows says it whole)
     */
    static @Nullable Microcopy programmeWords(@NonNull ScreenProgramme programme, @NonNull String name) {
        if (!programme.turns() && programme.brightness() == null && programme.brightnessHours().isEmpty()
                && programme.rows().stream().allMatch(ScreenProgramme.Row::readable)) {
            return null;
        }
        List<Microcopy> rows = new ArrayList<>();
        for (int index = 0; index < programme.rows().size(); index++) {
            ScreenProgramme.Row row = programme.rows().get(index);
            if (!row.readable()) {
                rows.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_row_unread").withArg("number", index + 1));
                continue;
            }
            rows.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_row").withArg("number", index + 1)
                .withArg("shows", Objects.requireNonNull(choiceOf(row.shows())).words(name))
                .withArg("when", whenWords(row.hours())).withArg("stays", staysWords(row)));
        }
        List<Microcopy> hours = new ArrayList<>();
        for (int index = 0; index < programme.brightnessHours().size(); index++) {
            ScreenProgramme.Brightness each = programme.brightnessHours().get(index);
            if (!each.readable()) {
                hours.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_row_unread")
                    .withArg("number", index + 1));
                continue;
            }
            hours.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_bright_hours").withArg("number", index + 1)
                .withArg("percent", Percent.of(each.percent()))
                .withArg("when", Objects.requireNonNull(each.hours()).words()));
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_programme")
            .withArg("rows", rows.isEmpty() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_no_rows")
                : Microcopy.list(rows))
            .withArg("brightness", programme.brightness() == null
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_unset")
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_percent")
                    .withArg("percent", Percent.of(programme.brightness())))
            .withArg("hours", hours.isEmpty() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_read_no_hours")
                : Microcopy.list(hours));
    }

    /** @return when a row shows, in words: "Always", or its hours */
    public static @NonNull Microcopy whenWords(@Nullable ScreenHours hours) {
        return hours == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_when_always") : hours.words();
    }

    /** @return how long a row stays, in words: its minutes */
    public static @NonNull Microcopy staysWords(ScreenProgramme.@NonNull Row row) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_stays").withArg("length",
            Duration.ofMinutes(row.minutes()));
    }

    private static @Nullable Map<?, ?> stored(@NonNull Row server, @NonNull String key) {
        return server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
            && capabilities.get(key) instanceof Map<?, ?> kept ? kept : null;
    }
}
