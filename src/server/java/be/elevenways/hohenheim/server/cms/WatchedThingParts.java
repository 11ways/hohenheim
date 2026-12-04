package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckKinds;
import be.elevenways.hohenheim.server.outside.CheckTargets;
import be.elevenways.hohenheim.server.outside.ReportIns;
import be.elevenways.hohenheim.server.outside.ReportsInCheck;
import be.elevenways.hohenheim.server.outside.WebCheck;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.PatchBase;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.TextBlockWidget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * A watched thing's add, change and remove, the operations its tool ({@code watch_set}, {@code delete}) runs and the
 * Addresses list's "Watch something elsewhere" places (board FO147 screen 5).
 *
 * AIDEV-NOTE: an administrator's surface, as the checks themselves are the installation's. Every rule of a thing is
 * judged here once, on the values it will hold after the call (a change is a patch over its stored values): its kind
 * is one CheckKinds holds, a web address is an http(s) address, a port has its port, a report-in thing has one of
 * the rhythms, an expected address is an address, the header is no header the fetcher writes itself. A report-in
 * thing's token is minted at its add and parked once for the caller's account ({@link TokenDisclosures#REPORT_INS},
 * read by {@link #claimWaiting}), never in the answer; a removed thing takes its outages and their history with it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WatchedThingParts {

    /** The subject of a thing's own operations: one thing. */
    public static final SubjectType<Row> SUBJECT = SubjectType.record(WatchedThingModel.REF);

    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /** The methods a web check asks with. */
    private static final List<String> METHODS = List.of("GET", "HEAD", "POST");

    /** Every setting of a thing, in the order the watch form lists them (board FO147 screen 5). */
    private static final List<Field<?, ?>> SETTINGS = List.of(WatchedThingModel.KIND, WatchedThingModel.ADDRESS,
        WatchedThingModel.PORT, WatchedThingModel.EXPECTED_ADDRESS, WatchedThingModel.NAME,
        WatchedThingModel.RHYTHM_MINUTES, WatchedThingModel.WORD, WatchedThingModel.EXPECTED_STATUS,
        WatchedThingModel.METHOD, WatchedThingModel.HEADER_NAME, WatchedThingModel.HEADER_VALUE,
        WatchedThingModel.SLOW_MILLIS, WatchedThingModel.ENABLED);

    /** The settings folded under "More": how a web address is asked, and whether it is asked at all. */
    private static final List<Field<?, ?>> MORE = List.of(WatchedThingModel.METHOD, WatchedThingModel.HEADER_NAME,
        WatchedThingModel.HEADER_VALUE, WatchedThingModel.SLOW_MILLIS, WatchedThingModel.ENABLED);

    private static final FormSpec FORM = form();

    /** Adds a thing to watch, answering its id. */
    public static final Operation<Void, OperationInput.Values, UUID> CREATE =
            Operation.declare(HohenheimIds.id("create_watched_thing"))
        .happened(OperationSentences.of("create_watched_thing"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("create_watched_thing"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("create_watched_thing_description"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(FORM))
        .result(UUID.class)
        .createdRecord(WatchedThingModel.MODEL_ID, thing -> thing)
        .command(COMMAND.onDatasource("default"))
        .register();

    /** Changes what is asked of a thing: only the settings sent. */
    public static final Operation<Row, OperationInput.Values, String> CHANGE =
            Operation.declare(HohenheimIds.id("change_watched_thing"))
        .happened(OperationSentences.of("change_watched_thing"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("change_watched_thing"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("change_watched_thing_description"))
        .one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(FORM))
        .patchable()
        .result(String.class)
        .command(COMMAND)
        .register();

    /** Stops watching a thing: it, its outages and their history go. */
    public static final Operation<Row, Void, Integer> DELETE =
            Operation.declare(HohenheimIds.id("delete_watched_thing"))
        .happened(OperationSentences.of("delete_watched_thing"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("delete_watched_thing"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_watched_thing_description"))
        .one(SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(COMMAND)
        .register();

    static {
        OperationHandlers.attach(CREATE).handle(call -> {
            Map<String, Object> values = new LinkedHashMap<>();
            Map<String, Object> sent = Objects.requireNonNull(call.input(), "a thing's settings are the input").coerced();
            for (Field<?, ?> field : SETTINGS) {
                values.put(field.getInputName(), sent.get(field.getInputName()));
            }
            judge(values);
            WatchedThingModel things = Models.get(WatchedThingModel.class);
            Row thing = things.createEmptyRow();
            UUID id = UUID.randomUUID();
            thing.set(WatchedThingModel.ID, id);
            write(thing, values);
            if (thing.get(WatchedThingModel.ENABLED) == null) {
                thing.set(WatchedThingModel.ENABLED, true);
            }
            things.save(thing);
            if (CheckKinds.REPORTS_IN.token().equals(thing.get(WatchedThingModel.KIND))) {
                park(Objects.requireNonNull(call.access(), "a thing is added by its caller"), id);
            }
            return id;
        });
        OperationHandlers.attach(CHANGE)
            .patchBase(PatchBase.ofValues(CHANGE, (thing, access) -> stored(Objects.requireNonNull(thing))))
            .handle(call -> {
                Row thing = call.subject();
                Map<String, Object> sent = Objects.requireNonNull(call.input(), "a change's settings").coerced();
                Set<String> patched = call.patched();
                Map<String, Object> values = stored(thing);
                List<String> changed = new ArrayList<>();
                for (Field<?, ?> field : SETTINGS) {
                    String name = field.getInputName();
                    if ((patched == null || patched.contains(name)) && sent.containsKey(name)
                            && !Objects.equals(sent.get(name), values.get(name))) {
                        values.put(name, sent.get(name));
                        changed.add(name);
                    }
                }
                if (changed.isEmpty()) {
                    return "unchanged";
                }
                judge(values);
                write(thing, values);
                Models.get(WatchedThingModel.class).save(thing);
                if (changed.contains(WatchedThingModel.KIND.getInputName())
                        && CheckKinds.REPORTS_IN.token().equals(thing.get(WatchedThingModel.KIND))) {
                    park(Objects.requireNonNull(call.access(), "a thing is changed by its caller"),
                        thing.get(WatchedThingModel.ID));
                }
                return "changed: " + String.join(", ", changed);
            });
        OperationHandlers.attach(DELETE).handle(call -> {
            Row thing = call.subject();
            UUID id = thing.get(WatchedThingModel.ID);
            SiteOutages.forgetThing(id);
            TokenDisclosures.REPORT_INS.drop(id);
            Models.get(WatchedThingModel.class).delete(thing);
            return 1;
        });
    }

    private WatchedThingParts() {
    }

    /**
     * The Addresses list's "Watch something elsewhere": the add's form in a dialog beside Add address (board FO147
     * screens 1 and 5); the list then holds the thing among its rows.
     */
    static @NonNull PanelAction<Row> watchAction() {
        return PanelAction.<Row, UUID>places(CREATE, ActionPlacement.HEADER,
                (request, thing) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_started")))
            .inlineInHeader(true)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.HOHENHEIM.of("create_watched_thing"))
                .confirmLabel(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_confirm"))
                .style(ActionStyle.PRIMARY).build())
            .build();
    }

    /**
     * The address each report-in thing the viewer just added calls, shown once below the Addresses list to the
     * account that added it ({@link #claimWaiting}); nothing once it was shown.
     *
     * @param things the things the list holds; only a report-in thing's address waits for anyone
     */
    static @NonNull WidgetTree waitingReports(@NonNull List<Row> things, @NonNull ListScope scope) {
        List<WidgetInstance> shown = new ArrayList<>();
        for (Row thing : things) {
            if (!CheckKinds.REPORTS_IN.token().equals(thing.get(WatchedThingModel.KIND))) {
                continue;
            }
            String waiting = claimWaiting(thing.get(WatchedThingModel.ID), scope.accessContext());
            if (waiting != null) {
                shown.add(TextBlockWidget.of(HohenheimMicrocopy.OUTSIDE_CHECK.of("report_in_waiting")
                    .withArg("name", CheckTargets.shownName(thing)).withArg("route", ReportIns.ROUTE)
                    .withArg("token", waiting.substring(waiting.indexOf(": ") + 2))));
            }
        }
        return shown.isEmpty() ? WidgetTree.empty() : new WidgetTree(shown);
    }

    /**
     * @return the watch form: the kind as one choice of the registered kinds, each setting shown for the kinds that
     *         read it, the word and the status side by side, how a web address is asked folded under "More"; none
     *         required (a change sends only some)
     */
    private static @NonNull FormSpec form() {
        FormSpec.Builder builder = FormSpec.builder();
        for (Field<?, ?> field : SETTINGS) {
            builder.add(field == WatchedThingModel.KIND ? kindChoice()
                : field == WatchedThingModel.METHOD ? methodChoice()
                : field == WatchedThingModel.RHYTHM_MINUTES ? rhythmChoice()
                : Plain.of(field));
        }
        String kind = WatchedThingModel.KIND.getInputName();
        String web = CheckKinds.WEB.token();
        builder.showWhen(WatchedThingModel.ADDRESS.getInputName(), kind, web, CheckKinds.PORT.token(),
                CheckKinds.NAME.token(), CheckKinds.PING.token())
            .showWhen(WatchedThingModel.PORT.getInputName(), kind, CheckKinds.PORT.token())
            .showWhen(WatchedThingModel.EXPECTED_ADDRESS.getInputName(), kind, CheckKinds.NAME.token())
            .showWhen(WatchedThingModel.RHYTHM_MINUTES.getInputName(), kind, CheckKinds.REPORTS_IN.token())
            .showWhen(WatchedThingModel.WORD.getInputName(), kind, web)
            .showWhen(WatchedThingModel.EXPECTED_STATUS.getInputName(), kind, web)
            .row(WatchedThingModel.WORD.getInputName(), WatchedThingModel.EXPECTED_STATUS.getInputName());
        for (Field<?, ?> field : MORE) {
            if (field != WatchedThingModel.ENABLED) {
                builder.showWhen(field.getInputName(), kind, web);
            }
        }
        return builder.section(new FormSection("more", HohenheimMicrocopy.WATCHED_THING.of("more"), null, null, true,
            MORE.stream().map(Field::getInputName).toList())).build();
    }

    /** @return the kind as one choice among the registered kinds, in their own words */
    private static @NonNull Select<String> kindChoice() {
        return Select.of(WatchedThingModel.KIND).options(OptionSource.supplied(() -> {
                List<FieldOption<String>> options = new ArrayList<>();
                for (String token : CheckKinds.tokens()) {
                    options.add(FieldOption.of(token, Objects.requireNonNull(CheckKinds.get(token)).label()));
                }
                return options;
            }))
            .presentation(Select.Presentation.SEGMENTS).build();
    }

    /** @return the method as one choice of those a web check asks with; protocol words, never localized */
    private static @NonNull Select<String> methodChoice() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String method : METHODS) {
            options.add(FieldOption.of(method, Microcopy.literal(method)));
        }
        return Select.of(WatchedThingModel.METHOD).options(OptionSource.of(options)).build();
    }

    /** @return the rhythm as one choice of those a report-in thing may keep, each in words ("Every day") */
    private static @NonNull Select<Integer> rhythmChoice() {
        List<FieldOption<Integer>> options = new ArrayList<>();
        for (int minutes : ReportsInCheck.RHYTHMS) {
            options.add(FieldOption.of(minutes, HohenheimMicrocopy.WATCHED_THING.of("rhythm_option")
                .withArg("minutes", minutes)));
        }
        return Select.of(WatchedThingModel.RHYTHM_MINUTES).options(OptionSource.of(options)).build();
    }

    /** @return a thing's stored settings by their input names */
    private static @NonNull Map<String, Object> stored(@NonNull Row thing) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (Field<?, ?> field : SETTINGS) {
            values.put(field.getInputName(), thing.get(field));
        }
        return values;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void write(@NonNull Row thing, @NonNull Map<String, Object> values) {
        for (Field field : SETTINGS) {
            Object value = values.get(field.getInputName());
            thing.set(field, value instanceof String text && text.isBlank() ? null : value);
        }
        String method = thing.get(WatchedThingModel.METHOD);
        if (method != null) {
            thing.set(WatchedThingModel.METHOD, method.toUpperCase(Locale.ROOT));
        }
    }

    /**
     * Judges the values a thing will hold.
     *
     * @throws Violations naming the first setting a rule refuses
     */
    private static void judge(@NonNull Map<String, Object> values) {
        String kind = text(values.get(WatchedThingModel.KIND.getInputName()));
        if (kind == null || CheckKinds.get(kind) == null) {
            throw refused(WatchedThingModel.KIND, kind, HohenheimMicrocopy.VIOLATIONS.of("watched_thing_kind_unknown")
                .withArg("kinds", String.join(", ", CheckKinds.tokens())));
        }
        String address = text(values.get(WatchedThingModel.ADDRESS.getInputName()));
        boolean reports = CheckKinds.REPORTS_IN.token().equals(kind);
        if (!reports && address == null) {
            throw refused(WatchedThingModel.ADDRESS, null,
                HohenheimMicrocopy.VIOLATIONS.of("watched_thing_address_needed"));
        }
        if (CheckKinds.WEB.token().equals(kind) && !webAddress(address)) {
            throw refused(WatchedThingModel.ADDRESS, address,
                HohenheimMicrocopy.VIOLATIONS.of("watched_thing_web_address"));
        }
        Object port = values.get(WatchedThingModel.PORT.getInputName());
        if (CheckKinds.PORT.token().equals(kind)
                && !(port instanceof Number number && number.intValue() > 0 && number.intValue() < 65536)) {
            throw refused(WatchedThingModel.PORT, port, HohenheimMicrocopy.VIOLATIONS.of("watched_thing_port"));
        }
        Object rhythm = values.get(WatchedThingModel.RHYTHM_MINUTES.getInputName());
        if (reports && !(rhythm instanceof Number minutes && ReportsInCheck.RHYTHMS.contains(minutes.intValue()))) {
            throw refused(WatchedThingModel.RHYTHM_MINUTES, rhythm, HohenheimMicrocopy.VIOLATIONS
                .of("watched_thing_rhythm").withArg("rhythms", String.join(", ", ReportsInCheck.RHYTHMS.stream()
                    .map(String::valueOf).toList())));
        }
        String method = text(values.get(WatchedThingModel.METHOD.getInputName()));
        if (method != null && !METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            throw refused(WatchedThingModel.METHOD, method, HohenheimMicrocopy.VIOLATIONS.of("watched_thing_method")
                .withArg("methods", String.join(", ", METHODS)));
        }
        String expected = text(values.get(WatchedThingModel.EXPECTED_ADDRESS.getInputName()));
        if (expected != null && IpRanges.parseLiteral(IpRanges.stripBrackets(expected)) == null) {
            throw refused(WatchedThingModel.EXPECTED_ADDRESS, expected,
                HohenheimMicrocopy.VIOLATIONS.of("watched_thing_expected_address"));
        }
        String header = text(values.get(WatchedThingModel.HEADER_NAME.getInputName()));
        if (header != null && (FetchRequest.FETCHER_OWNED_HEADERS.contains(header.toLowerCase(Locale.ROOT))
                || !header.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))) {
            throw refused(WatchedThingModel.HEADER_NAME, header, HohenheimMicrocopy.VIOLATIONS.of("watched_thing_header"));
        }
    }

    /** @return whether the address is an http(s) address with a host */
    private static boolean webAddress(@Nullable String address) {
        if (address == null) {
            return false;
        }
        try {
            URI uri = URI.create(address);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && WebCheck.hostOf(address) != null;
        } catch (IllegalArgumentException unreadable) {
            return false;
        }
    }

    private static @NonNull Violations refused(@NonNull Field<?, ?> field, @Nullable Object value,
                                               @NonNull Microcopy words) {
        return Violations.ofField(field.getInputName(), value, words);
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text.trim() : null;
    }

    /** Mints a report-in thing's token and parks it once for the caller's account, beside the thing's code. */
    private static void park(@NonNull AccessContext caller, @NonNull UUID thing) {
        String token = ReportIns.mint(thing);
        String code = RecordCodes.codeUnjudged(WatchedThingModel.MODEL_ID, String.valueOf(thing));
        TokenDisclosures.REPORT_INS.replace(caller, thing, code + ": " + token);
    }

    /**
     * The seam the watch form reads: a report-in thing's new token, shown once to the account that made it.
     *
     * @return "code: token", null when none waits for the viewer
     */
    public static @Nullable String claimWaiting(@NonNull UUID thing, @NonNull AccessContext viewer) {
        return TokenDisclosures.REPORT_INS.claim(viewer, thing);
    }
}
