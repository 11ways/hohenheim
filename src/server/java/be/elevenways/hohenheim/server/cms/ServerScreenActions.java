package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.ScreenLineView;
import be.elevenways.hohenheim.host.ServerScreenCard;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ScreenHours;
import be.elevenways.hohenheim.server.host.ScreenProgramme;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.plumage.component.CalendarEdits;
import be.elevenways.plumage.component.CalendarEntry;
import be.elevenways.plumage.component.ScheduleRow;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.FieldSlider;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TimeField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What a server's own screen shows, chosen by an operator: the one operation (on the server's Screen tab, in its strip
 * and reached from its graphics card's row in Devices, board FO157 screen 6) and the one mechanism behind it and
 * server_set's {@code screen} ({@link #choose}): the choice stored with who chose it, a link of a choice of no page
 * ended, the helper asked to show it.
 *
 * AIDEV-NOTE: a page's link is never made here: it is made where its address goes to the helper
 * (ServerScreens.apply, through ServerScreenLinks), as the account that chose, so a choice kept for later (its
 * programs missing, or an app holding the screen's card) opens a live page when it is shown. A choice whose programs
 * are missing is kept and said so: Install what is missing installs them (ProgramUses.SERVER_SCREEN), and the
 * minute's task shows it once a read finds them (ServerScreens.applyWhereNotShown).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerScreenActions {

    /** The choice's own entry: which kind of thing the screen shows. */
    public static final String SHOWS = "shows";

    /** server_set's argument naming what the screen shows. */
    public static final String SCREEN = "screen";

    /** server_set's entry: console, nothing, traffic, an address's code, an app's code or a web address. */
    static final FormEntry SCREEN_ENTRY = Plain.of(StringField.builder(SCREEN)
        .help(HohenheimMicrocopy.HELP.of("server_screen")).build());

    /** Chooses what the server's own screen shows. */
    public static final Operation<Row, OperationInput.Values, Microcopy> SET = StorageAreaActions
        .onServer("set_server_screen")
        .icon(Icon.of("display"))
        .notForAssistants("server_set screen chooses the same by one typed argument, through the same choice")
        .input(OperationInput.derived(form()))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    // -- the programme: its rows and its brightness (board FO166) --------------------------------------------------

    /** A row's or a brightness hour's place in its list, from 1: what Change and Remove act on. */
    public static final String ROW = "row";

    /** Whether a row or an hour shows always or at set hours. */
    public static final String WHEN = "when";

    /** The weekdays its hours begin on. */
    public static final String DAYS = "days";

    /** When its hours begin, by the office clock. */
    public static final String FROM = "from";

    /** When its hours end; before they begin runs past midnight. */
    public static final String UNTIL = "until";

    /** How long a row stays while others apply too, in whole minutes. */
    public static final String MINUTES = "minutes";

    /** A brightness in whole percent, 1 to 100. */
    public static final String PERCENT = "percent";

    /** The word of a row that shows at set hours. */
    private static final String AT_HOURS = "hours";

    private static final StringField WHEN_FIELD = StringField.builder(WHEN)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_when")).defaultValue(ScreenHours.ALWAYS).build();

    private static final StringField DAY_FIELD = StringField.builder("day").build();

    private static final ListField<String> DAYS_FIELD = ListField.<String>builder(DAY_FIELD).name(DAYS)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_days")).build();

    private static final TimeField FROM_FIELD = TimeField.builder(FROM)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_from")).build();

    private static final TimeField UNTIL_FIELD = TimeField.builder(UNTIL)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_until"))
        .help(HohenheimMicrocopy.HELP.of("screen_until")).build();

    /** How long a row stays, in whole minutes, the word beside the number (board FO166: "10 minutes"), stored as such. */
    private static final IntegerField MINUTES_FIELD = IntegerField.builder(MINUTES)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_stays_for"))
        .help(HohenheimMicrocopy.HELP.of("screen_stays_for"))
        .suffix(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_minutes_suffix"))
        .defaultValue(ScreenProgramme.DEFAULT_MINUTES).build();

    /** A brightness: whole percent 1 to 100 on a slider, its value said as a percent (0 is nothing, no brightness). */
    private static final IntegerField PERCENT_FIELD = IntegerField.builder(PERCENT)
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_brightness"))
        .slider(FieldSlider.percent(1, 100, 1)).required().build();

    private static final IntegerField ROW_FIELD = IntegerField.builder(ROW)
        .help(HohenheimMicrocopy.HELP.of("screen_row")).build();

    /** Adds a row to what the server's own screen shows: the choice's form, then when and for how long. */
    public static final Operation<Row, OperationInput.Values, Microcopy> ADD_ROW = StorageAreaActions
        .onServer("add_server_screen_row").icon(Icon.of("plus"))
        .input(OperationInput.derived(rowForm(false))).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /** Changes one row of what the server's own screen shows. */
    public static final Operation<Row, OperationInput.Values, Microcopy> CHANGE_ROW = StorageAreaActions
        .onServer("change_server_screen_row").icon(Icon.of("pencil"))
        .input(OperationInput.derived(rowForm(true))).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /** Removes one row; the last one gone, the screen shows its console. */
    public static final Operation<Row, OperationInput.Values, Microcopy> REMOVE_ROW = StorageAreaActions
        .onServer("remove_server_screen_row").icon(Icon.of("trash"))
        .input(OperationInput.derived(FormSpec.builder().add(Plain.of(ROW_FIELD)).build())).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /** Sets the usual brightness of the server's own screen; a percent is required (clearing is its own verb). */
    public static final Operation<Row, OperationInput.Values, Microcopy> SET_BRIGHTNESS = StorageAreaActions
        .onServer("set_server_screen_brightness").icon(Icon.of("sun"))
        .input(OperationInput.derived(FormSpec.builder().add(Plain.of(PERCENT_FIELD)).build()))
        .result(Microcopy.class).facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /**
     * Clears the usual brightness: Hohenheim stops writing the backlight and leaves it where it is; refused while
     * hours with another brightness exist.
     */
    public static final Operation<Row, Void, Microcopy> CLEAR_BRIGHTNESS = StorageAreaActions
        .onServer("clear_server_screen_brightness").icon(Icon.of("sun"))
        .input(OperationInput.none()).result(Microcopy.class).facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL).register();

    /** Adds hours with another brightness. */
    public static final Operation<Row, OperationInput.Values, Microcopy> ADD_BRIGHTNESS_HOURS = StorageAreaActions
        .onServer("add_server_screen_brightness_hours").icon(Icon.of("plus"))
        .input(OperationInput.derived(hoursForm(false))).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /** Changes hours with another brightness. */
    public static final Operation<Row, OperationInput.Values, Microcopy> CHANGE_BRIGHTNESS_HOURS = StorageAreaActions
        .onServer("change_server_screen_brightness_hours").icon(Icon.of("pencil"))
        .input(OperationInput.derived(hoursForm(true))).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    /** Removes hours with another brightness. */
    public static final Operation<Row, OperationInput.Values, Microcopy> REMOVE_BRIGHTNESS_HOURS = StorageAreaActions
        .onServer("remove_server_screen_brightness_hours").icon(Icon.of("trash"))
        .input(OperationInput.derived(FormSpec.builder().add(Plain.of(ROW_FIELD)).build())).result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE).command(CmsCommands.EXTERNAL).register();

    static {
        OperationHandlers.attach(SET)
            .handle(call -> {
                AccessContext caller = Objects.requireNonNull(call.access(), "a screen is chosen by its caller");
                return choose(call.subject(), chosenFrom(Objects.requireNonNull(call.input()), caller), caller);
            });
        OperationHandlers.attach(ADD_ROW).handle(call -> setRow(call.subject(), Objects.requireNonNull(call.input()),
            Objects.requireNonNull(call.access()), false));
        OperationHandlers.attach(CHANGE_ROW).handle(call -> setRow(call.subject(),
            Objects.requireNonNull(call.input()), Objects.requireNonNull(call.access()), true));
        OperationHandlers.attach(REMOVE_ROW).handle(call -> {
            ScreenProgramme programme = ServerScreens.programmeOf(call.subject());
            int index = placeIn(Objects.requireNonNull(call.input()), programme.rows().size());
            return choose(call.subject(), programme.withoutRow(index), Objects.requireNonNull(call.access()));
        });
        OperationHandlers.attach(SET_BRIGHTNESS).handle(call -> brighten(call.subject(),
            ServerScreens.programmeOf(call.subject()).withBrightness(percentOf(Objects.requireNonNull(call.input())
                .get(PERCENT))), Objects.requireNonNull(call.access())));
        OperationHandlers.attach(CLEAR_BRIGHTNESS).handle(call -> {
            ScreenProgramme programme = ServerScreens.programmeOf(call.subject());
            if (!programme.brightnessHours().isEmpty()) {
                throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "brightness kept while hours exist",
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_clear_hours")
                        .withArg("count", programme.brightnessHours().size()));
            }
            return brighten(call.subject(), programme.withBrightness(null), Objects.requireNonNull(call.access()));
        });
        OperationHandlers.attach(ADD_BRIGHTNESS_HOURS).handle(call -> setHours(call.subject(),
            Objects.requireNonNull(call.input()), Objects.requireNonNull(call.access()), false));
        OperationHandlers.attach(CHANGE_BRIGHTNESS_HOURS).handle(call -> setHours(call.subject(),
            Objects.requireNonNull(call.input()), Objects.requireNonNull(call.access()), true));
        OperationHandlers.attach(REMOVE_BRIGHTNESS_HOURS).handle(call -> {
            ScreenProgramme programme = ServerScreens.programmeOf(call.subject());
            int index = placeIn(Objects.requireNonNull(call.input()), programme.brightnessHours().size());
            return brighten(call.subject(), programme.withoutBrightnessHours(index),
                Objects.requireNonNull(call.access()));
        });
    }

    /** @return a row's form: the choice's own (kinds and their entries), then when and how long; its place to change */
    private static @NonNull FormSpec rowForm(boolean changes) {
        FormSpec.Builder form = FormSpec.builder();
        if (changes) {
            form.add(Plain.of(ROW_FIELD));
        }
        form.add(Select.of(StringField.builder(SHOWS)
                .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_head")).required().build())
            .options(OptionSource.dynamic(context -> kinds(context).stream()
                .filter(option -> !ServerScreens.CONSOLE.equals(option.value())).toList()))
            .presentation(Select.Presentation.ROWS).clearable(false).build());
        for (ScreenShows shows : ServerScreens.kinds()) {
            for (FormEntry entry : shows.entries()) {
                form.add(entry).showWhen(entry.name(), SHOWS, shows.token());
            }
        }
        addHours(form);
        return form.add(Plain.of(MINUTES_FIELD)).build();
    }

    /** @return an hour of another brightness's form: the brightness, then its hours; its place to change */
    private static @NonNull FormSpec hoursForm(boolean changes) {
        FormSpec.Builder form = FormSpec.builder();
        if (changes) {
            form.add(Plain.of(ROW_FIELD));
        }
        form.add(Plain.of(PERCENT_FIELD));
        form.add(Array.of(DAYS_FIELD, DAY_FIELD).options(OptionSource.of(weekdays())).toggles().build());
        return form.add(Plain.of(FROM_FIELD)).add(Plain.of(UNTIL_FIELD)).build();
    }

    /** Adds when: always or at set hours, the weekdays, from and until shown only for set hours. */
    private static void addHours(FormSpec.@NonNull Builder form) {
        form.add(Select.of(WHEN_FIELD).options(OptionSource.of(List.of(
                FieldOption.of(ScreenHours.ALWAYS, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_when_always")),
                FieldOption.of(AT_HOURS, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_when_hours")))))
            .presentation(Select.Presentation.SEGMENTS).clearable(false).build());
        form.add(Array.of(DAYS_FIELD, DAY_FIELD).options(OptionSource.of(weekdays())).toggles().build())
            .showWhen(DAYS, WHEN, AT_HOURS);
        form.add(Plain.of(FROM_FIELD)).showWhen(FROM, WHEN, AT_HOURS);
        form.add(Plain.of(UNTIL_FIELD)).showWhen(UNTIL, WHEN, AT_HOURS);
    }

    /** @return the weekdays as a toggle offers them, Monday first, by their ISO number */
    private static @NonNull List<FieldOption<String>> weekdays() {
        List<FieldOption<String>> days = new ArrayList<>();
        for (DayOfWeek day : DayOfWeek.values()) {
            days.add(FieldOption.of(String.valueOf(day.getValue()),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_day_short").withArg("day", day)));
        }
        return days;
    }

    /** Adds or changes a row, then shows the programme it makes (THE choice, {@link #choose}). */
    private static @NonNull Microcopy setRow(@NonNull Row server, OperationInput.@NonNull Values values,
                                             @NonNull AccessContext caller, boolean changes) {
        ScreenProgramme programme = ServerScreens.programmeOf(server);
        Integer index = changes ? placeIn(values, programme.rows().size()) : null;
        ServerScreens.Chosen chosen = chosenFrom(values, caller);
        if (ServerScreens.CONSOLE.equals(chosen.shows().token())) {
            throw Violations.ofField(SHOWS, values.get(SHOWS), HohenheimMicrocopy.VIOLATIONS.of("screen_console_row"));
        }
        ScreenHours hours = AT_HOURS.equals(values.get(WHEN)) ? hoursFrom(values) : null;
        Integer minutes = RawValues.positiveInt(values.get(MINUTES));
        if (values.get(MINUTES) != null && minutes == null) {
            throw Violations.ofField(MINUTES, values.get(MINUTES), HohenheimMicrocopy.VIOLATIONS.of("screen_minutes"));
        }
        return choose(server, programme.withRow(index, new ScreenProgramme.Row(Objects.requireNonNull(
            chosen.spelled()), hours, minutes == null ? ScreenProgramme.DEFAULT_MINUTES : minutes)), caller);
    }

    /** Adds or changes hours with another brightness, then sets the brightness they hold now. */
    private static @NonNull Microcopy setHours(@NonNull Row server, OperationInput.@NonNull Values values,
                                               @NonNull AccessContext caller, boolean changes) {
        ScreenProgramme programme = ServerScreens.programmeOf(server);
        if (programme.brightness() == null) {
            // Hours of another brightness stand against a usual one, which the backlight returns to after them.
            throw Violations.ofField(PERCENT, values.get(PERCENT),
                HohenheimMicrocopy.VIOLATIONS.of("screen_hours_no_usual"));
        }
        Integer index = changes ? placeIn(values, programme.brightnessHours().size()) : null;
        ScreenProgramme.Brightness hours = new ScreenProgramme.Brightness(percentOf(values.get(PERCENT)),
            hoursFrom(values));
        return brighten(server, programme.withBrightnessHours(index, hours), caller);
    }

    /**
     * @return the hours the values name: weekdays, from and until
     * @throws Violations naming the entry that names none
     */
    private static @NonNull ScreenHours hoursFrom(OperationInput.@NonNull Values values) {
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        if (values.get(DAYS) instanceof Collection<?> picked) {
            for (Object day : picked) {
                Integer number = RawValues.parsedInt(String.valueOf(day));
                if (number != null && number >= 1 && number <= 7) {
                    days.add(DayOfWeek.of(number));
                }
            }
        }
        if (days.isEmpty()) {
            throw Violations.ofField(DAYS, values.get(DAYS), HohenheimMicrocopy.VIOLATIONS.of("screen_days_none"));
        }
        LocalTime from = timeOf(values, FROM);
        LocalTime until = timeOf(values, UNTIL);
        if (from.equals(until)) {
            throw Violations.ofField(UNTIL, values.get(UNTIL), HohenheimMicrocopy.VIOLATIONS.of("screen_hours_none"));
        }
        return new ScreenHours(days, from, until);
    }

    private static @NonNull LocalTime timeOf(OperationInput.@NonNull Values values, @NonNull String entry) {
        Object given = values.get(entry);
        if (given instanceof LocalTime time) {
            return time;
        }
        try {
            return LocalTime.parse(String.valueOf(given));
        } catch (RuntimeException unread) {
            throw Violations.ofField(entry, given, HohenheimMicrocopy.VIOLATIONS.of("screen_time"));
        }
    }

    /** @return the list index a place from 1 names, refused naming {@link #ROW} for a place the list does not hold */
    private static int placeIn(OperationInput.@NonNull Values values, int size) {
        Integer place = RawValues.positiveInt(values.get(ROW));
        if (place == null || place > size) {
            throw Violations.ofField(ROW, values.get(ROW), HohenheimMicrocopy.VIOLATIONS.of("screen_row_none")
                .withArg("count", size));
        }
        return place - 1;
    }

    /** @return a whole percent 1 to 100, refused naming {@link #PERCENT} otherwise (0 is nothing, no brightness) */
    private static int percentOf(@Nullable Object given) {
        Integer percent = RawValues.positiveInt(given);
        if (percent == null || percent > 100) {
            throw Violations.ofField(PERCENT, given, HohenheimMicrocopy.VIOLATIONS.of("screen_percent"));
        }
        return percent;
    }

    /**
     * THE change of a screen's brightness: refused where its display cannot be dimmed or its helper is older than the
     * arm, else stored with the rows as they are and the brightness it holds now set at once.
     *
     * @return what it did, in words
     * @throws DomainRefusal {@code screen_refused} in its words
     */
    private static @NonNull Microcopy brighten(@NonNull Row server, @NonNull ScreenProgramme programme,
                                               @NonNull AccessContext caller) {
        ServerScreens.Machine machine = ServerScreens.machineOf(server);
        String name = machine.name();
        Microcopy unreached = ServerScreens.unreached(machine);
        if (unreached != null) {
            throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "brightness of " + name + " not set",
                unreached);
        }
        Microcopy not = ServerScreens.notDimmable(server);
        if (not != null && (programme.brightness() != null || !programme.brightnessHours().isEmpty())) {
            throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "brightness of " + name + " not set", not);
        }
        ServerScreens.store(server, programme, accountOf(caller));
        Integer now = programme.brightnessAt(OfficeZone.now());
        if (now == null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_left").withArg("server", name);
        }
        Microcopy refused = ServerScreens.brighten(server);
        return refused != null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_waits")
            .withArg("server", name).withArg("said", refused)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_now").withArg("server", name)
                .withArg("percent", Percent.of(now));
    }

    private ServerScreenActions() {
    }

    /** @return the choice's form: the kinds as rows, each kind's own entries shown while it is chosen */
    private static @NonNull FormSpec form() {
        FormSpec.Builder form = FormSpec.builder().add(Select.of(StringField.builder(SHOWS)
                .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_head")).required().build())
            .options(OptionSource.dynamic(ServerScreenActions::kinds)).presentation(Select.Presentation.ROWS)
            .clearable(false).build());
        for (ScreenShows shows : ServerScreens.kinds()) {
            for (FormEntry entry : shows.entries()) {
                form.add(entry).showWhen(entry.name(), SHOWS, shows.token());
            }
        }
        return form.build();
    }

    /**
     * @return the kinds as the choice offers them, each with its quiet words, naming the machine chosen for ("Lambik
     *         itself", whichever record of it the form is on), or this server where the form names none
     */
    private static @NonNull List<FieldOption<String>> kinds(@Nullable EditContext context) {
        Object record = context == null ? null : context.record();
        Microcopy server = record instanceof Row row ? Microcopy.literal(ServerScreens.machineOf(row).name())
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_this_server");
        return FieldOption.eachOf(ServerScreens.kinds(), ScreenShows::token,
            shows -> shows.label().withArg("server", server), shows -> shows.lead().withArg("server", server));
    }

    /** @return the choice the form's values name */
    private static ServerScreens.@NonNull Chosen chosenFrom(OperationInput.@NonNull Values values,
                                                           @NonNull AccessContext caller) {
        ScreenShows shows = ServerScreens.KINDS.get(Objects.toString(values.get(SHOWS), ""));
        if (shows == null) {
            throw Violations.ofField(SHOWS, values.get(SHOWS), HohenheimMicrocopy.VIOLATIONS.of("screen_unknown"));
        }
        return new ServerScreens.Chosen(shows, shows.valueFrom(values, caller));
    }

    /**
     * server_set's {@code screen}: what the text names, chosen after the call's other settings were written.
     *
     * @throws Violations naming the argument when the text names nothing a screen shows
     */
    static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text, @NonNull AccessContext caller) {
        if (text == null) {
            return () -> { };
        }
        ServerScreens.Chosen chosen = ServerScreens.parse(String.valueOf(text), caller);
        if (chosen == null) {
            throw Violations.ofField(SCREEN, text, HohenheimMicrocopy.VIOLATIONS.of("screen_unknown"));
        }
        return () -> choose(server, chosen, caller);
    }

    /**
     * server_set's {@code screen} and the Screen tab's choice before there were rows: the screen shows exactly this,
     * always; its rows before it are replaced by that one (none for the console), its brightness kept.
     *
     * @see #choose(Row, ScreenProgramme, AccessContext)
     */
    public static @NonNull Microcopy choose(@NonNull Row server, ServerScreens.@NonNull Chosen chosen,
                                            @NonNull AccessContext caller) {
        return choose(server, ServerScreens.programmeOf(server).showingAlways(chosen.spelled()), caller);
    }

    /**
     * THE choice of what the screen of a server's machine shows, from any record of that machine: refused in words
     * where it cannot be chosen (no shell reaches the machine, whatever is chosen; no display; a helper older than its
     * arms, judged of the record the screen is driven through), else stored with who chose it on the record the
     * machine's screen is kept on (ServerScreens#store), a link of a programme of no page ended, and the helper asked
     * to show what it holds now. A page chosen while the screen shows a page of Hohenheim's asks the helper nothing:
     * the open page draws the new choice in place, or takes the next turn (board FO166). While an app of any record of
     * the machine has the screen's card nothing is asked of the server at all.
     *
     * @return what it did, in words: the screen shows what the programme holds now, or it waits for programs or the
     *         helper's say (or a page's link that cannot be made), or it is kept while an app has the screen's card
     * @throws DomainRefusal {@code screen_refused} in its words
     */
    public static @NonNull Microcopy choose(@NonNull Row server, @NonNull ScreenProgramme programme,
                                            @NonNull AccessContext caller) {
        ServerScreens.Machine machine = ServerScreens.machineOf(server);
        Row keeper = machine.keeper();
        String name = machine.name();
        Microcopy unreached = ServerScreens.unreached(machine);
        if (unreached != null) {
            throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "screen of " + name + " not chosen",
                unreached);
        }
        ServerScreens.Showing after = ServerScreens.showingOn(programme, Now.instant());
        ScreenShows.Helper helper = after.helper();
        boolean pages = false;
        for (ScreenProgramme.Row row : programme.readableRows()) {
            pages |= Objects.requireNonNull(ServerScreens.choiceOf(row.shows())).shows().helper()
                == ScreenShows.Helper.PAGE;
        }
        // An app that has the card whole makes the screen its monitor: the choice is kept for when the card is the
        // server's again, the helper is not asked (its stored check judges), and the read's missing display is the
        // app's, not a refusal.
        boolean taken = machine.taken();
        Row through = machine.through();
        if (!programme.rows().isEmpty()) {
            // The verb runs now, through the record the screen is driven through: a stored check that refuses it is
            // asked once again first.
            Microcopy not = ServerScreens.notChoosable(taken || through == null ? server
                : PrivilegedHelperCheck.askedForVerb(through, PrivilegedHelper.Verb.SCREEN_SHOW), taken);
            if (not != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "screen of " + name + " not chosen",
                    not);
            }
        }
        ServerScreens.Showing before = ServerScreens.showingOf(keeper);
        ServerScreens.Read read = ServerScreens.readOf(keeper);
        boolean inPlace = read != null && read.showing(helper) && before.helper() == helper
            && (helper == ScreenShows.Helper.PAGE ? ServerScreenLinks.live(keeper)
                && (!programme.turns() || read.glass() >= ServerScreens.GLASS_SINCE) : programme.turns());
        if (!pages) {
            ServerScreenLinks.end(keeper, caller);
        }
        // The browser that shows an outside page itself is out of the open page's reach: it starts on it anew. A
        // screen taking turns never left its first page (ServerScreenPages).
        boolean outside = !before.programme().turns() && ServerScreens.addressOf(before.chosen()) != null
            && ServerScreens.askedOf(keeper).answer() == ServerScreens.Answer.PAGE;
        // A programme of no row leaves no record holding one, so the screen may be kept on another record after it.
        Row kept = ServerScreens.store(server, programme, accountOf(caller));
        Microcopy shows = after.chosen().words(name);
        if (taken) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_saved_held").withArg("server", name)
                .withArg("shows", shows);
        }
        if (ServerScreens.addressOf(after.chosen()) != null) {
            ServerScreens.askNow(kept);
        }
        if (inPlace && !outside) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
                .withArg("shows", shows);
        }
        List<String> missing = new ArrayList<>();
        HostShell shell = machine.shell();
        Map<String, Boolean> present = shell == null ? Map.of()
            : ServerProgramCheck.ask(shell, ProgramUses.SERVER_SCREEN.neededOn(kept));
        for (ServerProgram program : ProgramUses.SERVER_SCREEN.neededOn(kept)) {
            if (Boolean.FALSE.equals(present.get(program.command()))) {
                missing.add(program.command());
            }
        }
        if (!missing.isEmpty()) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_programs").withArg("server", name)
                .withArg("shows", shows).withArg("programs", Microcopy.list(missing.stream()
                    .map(Microcopy::literal).toList())).withArg("action", ServerPrograms.INSTALL_ACTION);
        }
        Microcopy refused = ServerScreens.apply(kept);
        if (refused != null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_helper").withArg("server", name)
                .withArg("shows", shows).withArg("said", refused);
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
            .withArg("shows", shows);
    }

    /**
     * @return the account a chooser acts as, which a later apply makes a page's link as; null for a chooser that owns
     *         no account (its page's link then cannot be made, and the read says so)
     */
    private static @Nullable UUID accountOf(@NonNull AccessContext caller) {
        PrincipalRef own = caller.principal().privateReference();
        return own != null && own.kind().account() ? own.id() : null;
    }

    /** @return the presets that open the choice on what is chosen now */
    private static @NonNull Map<String, Object> presets(@NonNull Row server) {
        return presets(ServerScreens.chosen(server));
    }

    /** @return the presets that open the choice on a choice */
    private static @NonNull Map<String, Object> presets(ServerScreens.@NonNull Chosen chosen) {
        Map<String, Object> presets = new LinkedHashMap<>();
        presets.put(SHOWS, chosen.shows().token());
        Integer app = ScreenShowsKinds.appOf(chosen);
        if (app != null) {
            presets.put(ScreenShowsKinds.APP, String.valueOf(app));
        }
        if (ServerScreens.addressOf(chosen) != null) {
            presets.put(ScreenShowsKinds.ADDRESS, chosen.value());
        }
        if (ScreenShowsKinds.trafficOf(chosen) != null && chosen.value() != null) {
            Integer site = HohenheimTraffic.siteOf(chosen.value());
            if (site != null) {
                presets.put(ScreenShowsKinds.TRAFFIC_ADDRESS, String.valueOf(site));
            }
        }
        if (chosen.shows() == ScreenShowsKinds.ITSELF) {
            presets.put(ScreenShowsKinds.LOOK, ScreenShowsKinds.lookOf(chosen.value()).spelled());
        }
        return presets;
    }

    /**
     * @return the presets that open Change on the row or the brightness hours at the place the invoke's item names
     *         (from 1); none for a place the programme does not hold
     */
    private static @NonNull Map<String, Object> linePresets(@NonNull Row server, @NonNull PanelRequest request,
                                                            boolean brightness) {
        ScreenProgramme programme = ServerScreens.programmeOf(server);
        Integer place = RawValues.positiveInt(request.conduit().getParameter(CmsEndpoints.ITEM_PARAM));
        Map<String, Object> presets = new LinkedHashMap<>();
        int size = brightness ? programme.brightnessHours().size() : programme.rows().size();
        if (place == null || place > size) {
            return presets;
        }
        ScreenHours hours;
        if (brightness) {
            ScreenProgramme.Brightness lit = programme.brightnessHours().get(place - 1);
            if (!lit.readable()) {
                return presets;
            }
            presets.put(PERCENT, lit.percent());
            hours = lit.hours();
        } else {
            ScreenProgramme.Row row = programme.rows().get(place - 1);
            if (!row.readable()) {
                return presets;
            }
            presets.putAll(presets(Objects.requireNonNull(ServerScreens.choiceOf(row.shows()))));
            presets.put(MINUTES, row.minutes());
            presets.put(WHEN, row.hours() == null ? ScreenHours.ALWAYS : AT_HOURS);
            hours = row.hours();
        }
        if (hours != null) {
            presets.put(DAYS, hours.days().stream().sorted().map(day -> String.valueOf(day.getValue())).toList());
            presets.put(FROM, hours.from().toString());
            presets.put(UNTIL, hours.until().toString());
        }
        return presets;
    }

    /**
     * The Screen tab of a server (board FO166 screen 1), in its strip wherever its helper read the screen (connected
     * or not), and reached from its graphics card's row in Devices too; a server whose screen was never read has none.
     * What shows now with what follows, the brightness with its hours, today in two strips, the rows with Change and
     * Remove, and "Add something to show": each verb one operation, the assistant's too (server_screen_set).
     */
    public static final class Tab implements RecordTab.Rendered<Row> {

        private static final ConfirmationSpec SHOW = ConfirmationSpec.of(
            HohenheimMicrocopy.HOHENHEIM.of("set_server_screen"), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show"),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show_lead"), ActionStyle.DEFAULT);

        /** While an app has the card: the choice is saved, and nothing changes on the screen now. */
        private static final ConfirmationSpec SAVE = ConfirmationSpec.of(
            HohenheimMicrocopy.HOHENHEIM.of("set_server_screen"), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_save"),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_save_lead"), ActionStyle.DEFAULT);

        private static final PanelAction<Row> CHOOSE = PanelAction.<Row, Microcopy>places(SET, ActionPlacement.PAGE,
                (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(SHOW)
            .dynamicConfirmation(server -> ServerScreens.taken(server) ? SAVE : SHOW)
            .selectedByRoute(server -> String.valueOf((Object) server.get(HostModel.ID)))
            .build();

        /** "Add something to show": the dialog that exists, plus when and for how long (board FO166 screen 2). */
        private static final PanelAction<Row> ADD = PanelAction.<Row, Microcopy>places(ADD_ROW, ActionPlacement.ROW,
                (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(dialog("screen_add_title", "screen_add_confirm"))
            .dynamicConfirmation(server -> dialogOf(server, "screen_add_title", "screen_add_confirm"))
            .inWideDialog()
            .build();

        private static final PanelAction<Row> CHANGE = PanelAction.<Row, Microcopy>places(CHANGE_ROW,
                ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .perItem(ROW)
            .confirmation(dialog("screen_change_title", "screen_change_confirm"))
            .dynamicConfirmation(server -> dialogOf(server, "screen_change_title", "screen_change_confirm"))
            .inputValues((server, request) -> linePresets(server, request, false))
            .inWideDialog()
            .build();

        private static final PanelAction<Row> REMOVE = PanelAction.<Row, Microcopy>places(REMOVE_ROW,
                ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .perItem(ROW)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_remove"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_remove_lead"), ActionStyle.DESTRUCTIVE))
            .build();

        /**
         * The usual brightness, drawn as its own form on the tab: a slider whose every change is written as it is
         * dragged (board FO166), a refusal returning it to what is stored.
         */
        private static final PanelAction<Row> BRIGHTNESS = PanelAction.<Row, Microcopy>places(SET_BRIGHTNESS,
                ActionPlacement.PAGE, (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(dialog("screen_brightness_title", "screen_brightness_confirm"))
            .selectedByRoute(server -> String.valueOf((Object) server.get(HostModel.ID)))
            .inputValues((server, request) -> usualOf(server))
            .appliesOnChange()
            .build();

        /**
         * @return the usual brightness the slider stands at: the stored one, else the backlight's level as read
         *
         * AIDEV-NOTE: read from the server's record as stored NOW, never the row the request bound: an applying form's
         * answer reopens on these values after its write (PanelActionInvocations.reopened hands the subject as bound
         * before the write), and a lost write later returns the slider to the last answer's values.
         */
        private static @NonNull Map<String, Object> usualOf(@NonNull Row bound) {
            Row stored = Models.get(HostModel.class).findById(bound.get(HostModel.ID));
            Row server = stored != null ? stored : bound;
            Integer usual = ServerScreens.programmeOf(server).brightness();
            ServerScreens.Read read = ServerScreens.readOf(server);
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(PERCENT, usual != null ? usual
                : read != null && read.backlight() != null ? read.backlight().percent() : null);
            return values;
        }

        private static final PanelAction<Row> ADD_HOURS = PanelAction.<Row, Microcopy>places(ADD_BRIGHTNESS_HOURS,
                ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(dialog("screen_hours_add_title", "screen_hours_add_confirm"))
            .build();

        /** "Leave the backlight as it is": shown while a usual brightness is set and no hours stand against it. */
        private static final PanelAction<Row> CLEAR = PanelAction.<Row, Microcopy>places(CLEAR_BRIGHTNESS,
                ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_clear"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_clear_lead"), ActionStyle.DEFAULT))
            .build();

        private static final PanelAction<Row> CHANGE_HOURS = PanelAction.<Row, Microcopy>places(
                CHANGE_BRIGHTNESS_HOURS, ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .perItem(ROW)
            .confirmation(dialog("screen_hours_change_title", "screen_change_confirm"))
            .inputValues((server, request) -> linePresets(server, request, true))
            .build();

        private static final PanelAction<Row> REMOVE_HOURS = PanelAction.<Row, Microcopy>places(
                REMOVE_BRIGHTNESS_HOURS, ActionPlacement.ROW, (request, told) -> CmsActionResult.refreshWithToast(told))
            .perItem(ROW)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_remove"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_hours_remove_lead"), ActionStyle.DESTRUCTIVE))
            .build();

        @Override public @NonNull Identifier id() { return HohenheimIds.id("server_screen"); }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_tab"); }
        @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SCREEN; }
        @Override public @NonNull Icon icon() { return Icon.of("display"); }

        @Override
        public boolean visibleFor(@NonNull Row server, @NonNull AccessContext access) {
            return ServerScreens.readOf(server) != null;
        }

        @Override
        public @NonNull List<PanelAction<Row>> actions() {
            return List.of(CHOOSE, ADD, CHANGE, REMOVE, BRIGHTNESS, CLEAR, ADD_HOURS, CHANGE_HOURS, REMOVE_HOURS);
        }

        /** @return a dialog naming no machine, the fallback its record's own dialog replaces */
        private static @NonNull ConfirmationSpec dialog(@NonNull String title, @NonNull String confirm) {
            Microcopy server = HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_this_server");
            return ConfirmationSpec.builder().title(HohenheimMicrocopy.SERVER_OVERVIEW.of(title).withArg("server",
                    server)).confirmLabel(HohenheimMicrocopy.SERVER_OVERVIEW.of(confirm).withArg("server", server))
                .build();
        }

        /** @return a row's dialog naming the machine: "Show on Lambik's screen", "Add it to Lambik's screen" */
        private static @NonNull ConfirmationSpec dialogOf(@NonNull Row server, @NonNull String title,
                                                          @NonNull String confirm) {
            Microcopy name = Microcopy.literal(ServerScreens.machineOf(server).name());
            return ConfirmationSpec.builder().title(HohenheimMicrocopy.SERVER_OVERVIEW.of(title).withArg("server", name))
                .confirmLabel(HohenheimMicrocopy.SERVER_OVERVIEW.of(confirm).withArg("server", name)).build();
        }

        @Override
        public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
            Conduit conduit = request.conduit();
            String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS, server.get(HostModel.ID),
                this.slug()).toUrl();
            String name = ServerScreens.machineOf(server).name();
            Microcopy display = ServerScreens.displayWords(server);
            List<String> takenBy = ServerScreens.takenBy(server);
            Microcopy waits = ServerScreens.notChoosable(server, !takenBy.isEmpty());
            ServerScreens.Showing showing = ServerScreens.showingOf(server);
            ScreenProgramme programme = showing.programme();
            Microcopy shows = takenBy.isEmpty() ? nowWords(showing, name)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_held_lead").withArg("server", name)
                    .withArg("app", Microcopy.list(takenBy.stream().map(Microcopy::literal).toList()))
                    .withArg("shows", showing.chosen().words(name));
            // Brightness: shown only where the display can be dimmed from Linux; else one line says so.
            Microcopy notDimmable = ServerScreens.notDimmable(server);
            ServerScreens.Read read = ServerScreens.readOf(server);
            boolean dimmable = notDimmable == null && read != null && read.backlight() != null;
            PageFormState brightness = null;
            if (dimmable) {
                Map<String, Object> usual = usualOf(server);
                try {
                    brightness = PageActions.open(request, this, server, BRIGHTNESS.id(), usual)
                        instanceof PageActions.Form opened ? opened.state() : null;
                } catch (DomainRefusal withheld) {
                    brightness = null;
                }
            }
            Microcopy brightnessLead = !dimmable ? (notDimmable != null && read != null && read.backlight() != null
                ? notDimmable : null)
                : programme.brightness() == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_left_lead")
                    .withArg("server", name)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_brightness_lead").withArg("server", name);
            String refused = dimmable ? ServerScreens.brightnessRefused(server) : null;
            List<ScreenLineView> lit = new ArrayList<>();
            for (int index = 0; index < programme.brightnessHours().size(); index++) {
                ScreenProgramme.Brightness each = programme.brightnessHours().get(index);
                String item = String.valueOf(index + 1);
                InvokeActionState remove = relabel(CmsSupport.tabAction(request, REMOVE_HOURS, HohenheimSlugs.HOSTS,
                    server, this.slug(), item, pageUrl), "screen_remove");
                if (!each.readable()) {
                    lit.add(new ScreenLineView(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_line_unread")
                        .asString(conduit), "", "", "", false, null, remove));
                    continue;
                }
                lit.add(new ScreenLineView(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_percent")
                    .withArg("percent", Percent.of(each.percent())).asString(conduit), "",
                    Objects.requireNonNull(each.hours()).words().asString(conduit), "", false,
                    relabel(CmsSupport.tabAction(request, CHANGE_HOURS, HohenheimSlugs.HOSTS, server, this.slug(),
                        item, pageUrl), "screen_change"), remove));
            }
            List<ScreenLineView> rows = new ArrayList<>();
            for (int index = 0; index < programme.rows().size(); index++) {
                ScreenProgramme.Row row = programme.rows().get(index);
                String item = String.valueOf(index + 1);
                InvokeActionState remove = relabel(CmsSupport.tabAction(request, REMOVE, HohenheimSlugs.HOSTS, server,
                    this.slug(), item, pageUrl), "screen_remove");
                if (!row.readable()) {
                    // AIDEV-NOTE: a row a newer build wrote (or hours this build cannot read) is kept as stored and
                    // offers only its removal: a change would replace what this build cannot show.
                    rows.add(new ScreenLineView(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_line_unread")
                        .asString(conduit), "", "", "", false, null, remove));
                    continue;
                }
                ServerScreens.Chosen chosen = Objects.requireNonNull(ServerScreens.choiceOf(row.shows()));
                String label = chosen.shows().label().withArg("server", name).asString(conduit);
                String quiet = chosen.words(name).asString(conduit);
                // A kind whose words say no more than its label ("Lambik itself") shows them once.
                rows.add(new ScreenLineView(label, quiet.equalsIgnoreCase(label) ? "" : quiet,
                    ServerScreens.whenWords(row.hours()).asString(conduit),
                    (alone(programme, index) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_whole_time")
                        : ServerScreens.staysWords(row)).asString(conduit), showing.turn().row() == index,
                    relabel(CmsSupport.tabAction(request, CHANGE, HohenheimSlugs.HOSTS, server, this.slug(), item,
                        pageUrl), "screen_change"), remove));
            }
            LocalDate today = OfficeZone.today();
            // The choice of one thing shown always stays where it was for a screen that takes no turns, so a screen
            // nobody gave a list reads as before; a list's own rows govern once it takes turns.
            PageFormState form = null;
            if (waits == null && !programme.turns()) {
                try {
                    form = PageActions.open(request, this, server, CHOOSE.id(), presets(server))
                        instanceof PageActions.Form opened ? opened.state() : null;
                } catch (DomainRefusal withheld) {
                    form = null;
                }
            }
            ServerScreenCard card = new ServerScreenCard(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_title").withArg("server", name).asString(conduit),
                display == null ? null : display.asString(conduit), shows.asString(conduit),
                waits == null ? null : waits.asString(conduit), brightness,
                brightnessLead == null ? null : brightnessLead.asString(conduit),
                refused == null ? null : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_refused")
                    .withArg("server", name).withArg("said", refused).asString(conduit), lit,
                dimmable ? CmsSupport.tabAction(request, ADD_HOURS, HohenheimSlugs.HOSTS, server, this.slug(),
                    pageUrl) : null,
                dimmable && programme.brightness() != null && programme.brightnessHours().isEmpty()
                    ? CmsSupport.tabAction(request, CLEAR, HohenheimSlugs.HOSTS, server, this.slug(), pageUrl) : null,
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_today").withArg("server", name).asString(conduit),
                today.toString(), strips(programme, today, name, dimmable), rows, form,
                waits == null ? CmsSupport.tabAction(request, ADD, HohenheimSlugs.HOSTS, server, this.slug(),
                    pageUrl) : null,
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_note").withArg("server", name).asString(conduit));
            Map<String, Object> vars = new HashMap<>();
            vars.put("title", card.title());
            vars.put("head", recordHead(conduit));
            vars.put("card", card);
            return new RenderTemplateResult(HohenheimTemplateIds.SERVER_SCREEN_CHOICE, vars);
        }

        /** @return an offered action named by that word, null where it is not offered */
        private static @Nullable InvokeActionState relabel(@Nullable InvokeActionState action, @NonNull String key) {
            return action == null ? null : CmsSupport.relabelled(action, HohenheimMicrocopy.SERVER_OVERVIEW.of(key));
        }

        /**
         * @return the display line's second half: "It shows Lambik itself now, for 6 more minutes, then Traffic.",
         *         "It shows its console now." for a screen whose programme does not change by the clock
         */
        private static @NonNull Microcopy nowWords(ServerScreens.@NonNull Showing showing, @NonNull String name) {
            Instant until = showing.turn().until();
            if (until == null) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now").withArg("server", name)
                    .withArg("shows", showing.chosen().words(name));
            }
            long minutes = Math.max(1, Duration.between(Now.instant(), until).toSeconds() / 60
                + (Duration.between(Now.instant(), until).toSeconds() % 60 == 0 ? 0 : 1));
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_then").withArg("server", name)
                .withArg("shows", showing.chosen().words(name)).withArg("left", Duration.ofMinutes(minutes))
                .withArg("next", showing.next().words(name));
        }

        /** @return whether the row shows alone whenever it shows: a timed row no other row's hours overlap */
        private static boolean alone(@NonNull ScreenProgramme programme, int index) {
            ScreenProgramme.Row row = programme.rows().get(index);
            if (row.hours() == null) {
                return programme.readableRows().stream().filter(other -> other.hours() == null).count() == 1;
            }
            for (int other = 0; other < programme.rows().size(); other++) {
                ScreenHours hours = programme.rows().get(other).readable() ? programme.rows().get(other).hours() : null;
                if (other != index && hours != null && overlap(row.hours(), hours)) {
                    return false;
                }
            }
            return true;
        }

        /** @return whether two hours hold at one minute of a week, judged on every minute of a week */
        private static boolean overlap(@NonNull ScreenHours one, @NonNull ScreenHours other) {
            LocalDateTime start = LocalDate.of(2024, 1, 1).atStartOfDay();
            for (int minute = 0; minute < 7 * 24 * 60 + 24 * 60; minute += 1) {
                LocalDateTime at = start.plusMinutes(minute);
                if (one.holds(at) && other.holds(at)) {
                    return true;
                }
            }
            return false;
        }

        /** @return today's two strips: what shows through the day, and how bright where it can be dimmed */
        private static @NonNull List<ScheduleRow> strips(@NonNull ScreenProgramme programme, @NonNull LocalDate day,
                                                         @NonNull String name, boolean dimmable) {
            List<CalendarEntry> shown = new ArrayList<>();
            for (ScreenProgramme.Stretch stretch : programme.day(day)) {
                List<Microcopy> parts = new ArrayList<>();
                for (int index : stretch.rows()) {
                    parts.add(Objects.requireNonNull(ServerScreens.choiceOf(programme.rows().get(index).shows()))
                        .shows().label().withArg("server", Microcopy.literal(name)));
                }
                Microcopy label = parts.isEmpty() ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_strip_console")
                    : parts.size() == 1 ? parts.getFirst()
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_strip_turns").withArg("rows", Microcopy.list(parts));
                shown.add(entry("shows-" + stretch.from(), day, stretch.from(), stretch.until(), label));
            }
            List<ScheduleRow> strips = new ArrayList<>();
            strips.add(new ScheduleRow("shows", HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_strip_shows"), null,
                shown, List.of(), true));
            if (dimmable) {
                List<CalendarEntry> lit = new ArrayList<>();
                for (ScreenProgramme.Lit stretch : programme.brightnessDay(day)) {
                    lit.add(entry("lit-" + stretch.from(), day, stretch.from(), stretch.until(),
                        stretch.percent() == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_unset")
                            : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_bright_percent")
                                .withArg("percent", Percent.of(stretch.percent()))));
                }
                strips.add(new ScheduleRow("brightness", HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_brightness"),
                    null, lit, List.of(), true));
            }
            return strips;
        }

        private static @NonNull CalendarEntry entry(@NonNull String value, @NonNull LocalDate day,
                                                    @NonNull LocalTime from, @Nullable LocalTime until,
                                                    @NonNull Microcopy label) {
            return new CalendarEntry(value, day.atTime(from).toString(),
                (until == null ? day.plusDays(1).atStartOfDay() : day.atTime(until)).toString(), label, null, null,
                null, CalendarEdits.NONE);
        }
    }
}
