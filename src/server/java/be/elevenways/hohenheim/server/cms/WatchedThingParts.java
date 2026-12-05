package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.outside.AskedNow;
import be.elevenways.hohenheim.server.outside.CheckKinds;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTarget;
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
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.SummaryLine;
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
import java.util.function.Function;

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
        WatchedThingModel.ASKED_FROM, WatchedThingModel.METHOD, WatchedThingModel.HEADER_NAME,
        WatchedThingModel.HEADER_VALUE, WatchedThingModel.SLOW_MILLIS, WatchedThingModel.ENABLED);

    /** The settings folded under "More": how a web address is asked, and whether it is asked at all. */
    private static final List<Field<?, ?>> MORE = List.of(WatchedThingModel.METHOD, WatchedThingModel.HEADER_NAME,
        WatchedThingModel.HEADER_VALUE, WatchedThingModel.SLOW_MILLIS, WatchedThingModel.ENABLED);

    /** A blank help: the label says it on screen, and the field's own words stay its tools' description. */
    private static final Function<EditContext, Microcopy> QUIET = context -> Microcopy.literal("");

    /** The value of "Every server", the asked-from select's own empty choice: a thing every server asks. */
    private static final String EVERY_SERVER = "";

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

    /**
     * Asks what the watch form describes once now, from every server that may ask it, and says what it saw; nothing is
     * added or kept (watch_set's ask_now, the tool's twin of the form's "Asked just now").
     */
    public static final Operation<Void, OperationInput.Values, Microcopy> ASK_NOW =
            Operation.declare(HohenheimIds.id("ask_watched_thing"))
        .happened(OperationSentences.of("ask_watched_thing"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("ask_watched_thing"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("ask_watched_thing_description"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(FORM))
        .result(Microcopy.class)
        .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(CREATE).handle(call -> {
            Map<String, Object> values = new LinkedHashMap<>();
            Map<String, Object> sent = Objects.requireNonNull(call.input(), "a thing's settings are the input").coerced();
            for (Field<?, ?> field : SETTINGS) {
                values.put(field.getInputName(), sent.get(field.getInputName()));
            }
            defaulted(values);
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
                    // The secret reads blank wherever it is shown again (the change form): blank keeps it.
                    boolean keptSecret = field == WatchedThingModel.HEADER_VALUE && text(sent.get(name)) == null;
                    if ((patched == null || patched.contains(name)) && sent.containsKey(name) && !keptSecret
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
        OperationHandlers.attach(ASK_NOW).handle(call -> {
            Map<String, Object> sent = Objects.requireNonNull(call.input(), "a thing's settings are the input").coerced();
            Map<String, Object> values = new LinkedHashMap<>();
            for (Field<?, ?> field : SETTINGS) {
                values.put(field.getInputName(), sent.get(field.getInputName()));
            }
            defaulted(values);
            judge(values);
            return Objects.requireNonNull(asked(values, null), "judged values describe a thing this build asks");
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
            // Wide enough for the kinds on one line and the word beside the status (board FO147 screen 5).
            .inWideDialog()
            // The form opens on a web address, the kind most things are, and a thing that reports in on the board's
            // every day (board FO147 screen 5).
            .inputValues((subject, request) -> Map.<String, Object>of(WatchedThingModel.KIND.getInputName(),
                CheckKinds.WEB.token(), WatchedThingModel.RHYTHM_MINUTES.getInputName(), ReportsInCheck.DEFAULT_RHYTHM))
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.HOHENHEIM.of("create_watched_thing"))
                .confirmLabel(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_confirm"))
                .style(ActionStyle.PRIMARY).build())
            .build();
    }

    /**
     * A watched thing's own actions where it stands among the Addresses: its row opens the watch form for a change
     * (board FO147 draws it no page of its own), and that form's footer offers to stop watching it.
     */
    static @NonNull List<PanelAction<Row>> besideActions() {
        return List.of(changeAction(), removeAction());
    }

    /** The watch form over the thing's stored settings, its header's secret never sent back to the browser. */
    private static @NonNull PanelAction<Row> changeAction() {
        ConfirmationSpec confirm = ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.HOHENHEIM.of("change_watched_thing"))
            .confirmLabel(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_change_confirm")).build();
        return PanelAction.<Row, String>places(CHANGE, ActionPlacement.ROW,
                (request, said) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_changed")
                    .withArg("name", CheckTargets.shownName(Objects.requireNonNull(request.subject())))))
            .inlineInRow(false)
            .inWideDialog()
            .rowDefault()
            .confirmation(confirm)
            // Named by the thing it changes, as the list names it.
            .dynamicConfirmation(thing -> ConfirmationSpec.builder()
                .title(Microcopy.literal(CheckTargets.shownName(thing)))
                .confirmLabel(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_change_confirm")).build())
            .dialogAction(DELETE.id())
            .inputValues((thing, request) -> {
                Map<String, Object> values = stored(thing);
                values.remove(WatchedThingModel.HEADER_VALUE.getInputName());
                values.values().removeIf(Objects::isNull);
                return values;
            })
            .build();
    }

    /** Stops watching the thing: it, its outages and their history go. */
    private static @NonNull PanelAction<Row> removeAction() {
        return PanelAction.<Row, Integer>places(DELETE, ActionPlacement.ROW,
                (request, removed) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.OUTSIDE_CHECK
                    .of("watch_stopped")))
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.HOHENHEIM.of("delete_watched_thing"))
                .body(HohenheimMicrocopy.OUTSIDE_CHECK.of("watch_stop_body"))
                .confirmLabel(HohenheimMicrocopy.HOHENHEIM.of("delete_watched_thing"))
                .style(ActionStyle.DESTRUCTIVE).build())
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
            // Each label says what its field is: the form says one quiet sentence, under the word and the status
            // (board FO147 screen 5); the fields keep their own words for the tools.
            builder.add(field == WatchedThingModel.KIND ? kindChoice()
                : field == WatchedThingModel.METHOD ? methodChoice()
                : field == WatchedThingModel.RHYTHM_MINUTES ? rhythmChoice()
                : field == WatchedThingModel.ASKED_FROM ? askerChoice()
                : field == WatchedThingModel.EXPECTED_STATUS ? Plain.of(field).withContextHelp(context ->
                    HohenheimMicrocopy.WATCHED_THING.of("watch_optional_note"))
                : Plain.of(field).withContextHelp(QUIET));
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
            // A ping and a report are asked by the server that holds them alone: nothing to choose.
            .showWhen(WatchedThingModel.ASKED_FROM.getInputName(), kind, web, CheckKinds.PORT.token(),
                CheckKinds.NAME.token())
            .row(WatchedThingModel.WORD.getInputName(), WatchedThingModel.EXPECTED_STATUS.getInputName());
        for (Field<?, ?> field : MORE) {
            if (field != WatchedThingModel.ENABLED) {
                builder.showWhen(field.getInputName(), kind, web);
            }
        }
        // One step whose summary reads its own answers: the form's validation-only lane asks the thing once and says
        // what it saw ("Asked just now"), writing nothing.
        builder.step(new FormStep("watch", HohenheimMicrocopy.HOHENHEIM.of("create_watched_thing"), null,
            SETTINGS.stream().map(Field::getInputName).toList()).summarizedWithItsOwn(WatchedThingParts::askedJustNow));
        return builder.section(HohenheimFormSections.collapsed(HohenheimFormSections.WATCH_MORE,
            MORE.stream().map(Field::getInputName).toList())).build();
    }

    /**
     * The watch form's summary of its own answers: the thing as they describe it, asked once now from every server
     * that may ask it, in AskedNow's sentence; nothing while a rule refuses the answers.
     *
     * AIDEV-NOTE: the answers' secret reads blank (StepAnswers), so a change keeps the stored header value and a new
     * thing is asked without one.
     */
    private static @NonNull List<SummaryLine> askedJustNow(@NonNull StepAnswers answers) {
        Row subject = answers.subject(Row.class);
        Map<String, Object> values = subject == null ? new LinkedHashMap<>() : stored(subject);
        for (Field<?, ?> field : SETTINGS) {
            Object answer = answers.get(field.getInputName());
            // The secret reads blank in every answer: a change keeps its stored value; any other blank clears.
            if (answer != null && !(field == WatchedThingModel.HEADER_VALUE && answer instanceof String text
                    && text.isBlank())) {
                values.put(field.getInputName(), answer);
            }
        }
        Microcopy said = asked(values, subject == null ? null : subject.get(WatchedThingModel.ID));
        return said == null ? List.of()
            : List.of(new SummaryLine(HohenheimMicrocopy.OUTSIDE_CHECK.of("asked_now_label"), said));
    }

    /**
     * The thing these values describe, asked once now (AskedNow), never stored.
     *
     * @param id the stored thing's id, null for one not added yet
     * @return what was seen in one sentence; null while a rule refuses the values
     */
    private static @Nullable Microcopy asked(@NonNull Map<String, Object> values, @Nullable UUID id) {
        try {
            judge(values);
        } catch (Violations refused) {
            return null;
        }
        Row trial = Models.get(WatchedThingModel.class).createEmptyRow();
        trial.set(WatchedThingModel.ID, id == null ? UUID.randomUUID() : id);
        write(trial, values);
        CheckTarget target = CheckTargets.trial(LinkedServers.ownName(), trial);
        return target == null ? null : AskedNow.ask(target);
    }

    /** @return the servers a thing may be asked from: every one that can, or one of the servers that ask in rounds */
    private static @NonNull Select<String> askerChoice() {
        return Select.of(WatchedThingModel.ASKED_FROM).options(OptionSource.dynamic(context -> {
            List<FieldOption<String>> options = new ArrayList<>();
            options.add(FieldOption.of(EVERY_SERVER, HohenheimMicrocopy.WATCHED_THING.of("asked_from_every")));
            for (String asker : CheckRounds.askerNames()) {
                // A server's name is data, never a translation key.
                options.add(FieldOption.of(asker, Microcopy.literal(asker)));
            }
            return options;
        })).contextHelp(QUIET).build();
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
            .presentation(Select.Presentation.SEGMENTS).contextHelp(QUIET).build();
    }

    /** @return the method as one choice of those a web check asks with; protocol words, never localized */
    private static @NonNull Select<String> methodChoice() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (String method : METHODS) {
            options.add(FieldOption.of(method, Microcopy.literal(method)));
        }
        return Select.of(WatchedThingModel.METHOD).options(OptionSource.of(options)).contextHelp(QUIET).build();
    }

    /** @return the rhythm as one choice of those a report-in thing may keep, each in words ("Every day") */
    private static @NonNull Select<Integer> rhythmChoice() {
        List<FieldOption<Integer>> options = new ArrayList<>();
        for (int minutes : ReportsInCheck.RHYTHMS) {
            options.add(FieldOption.of(minutes, HohenheimMicrocopy.WATCHED_THING.of("rhythm_option")
                .withArg("minutes", minutes)));
        }
        return Select.of(WatchedThingModel.RHYTHM_MINUTES).options(OptionSource.of(options)).contextHelp(QUIET)
            .build();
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
        String askedFrom = text(values.get(WatchedThingModel.ASKED_FROM.getInputName()));
        if (askedFrom != null && !CheckRounds.askerNames().contains(askedFrom)) {
            throw refused(WatchedThingModel.ASKED_FROM, askedFrom, HohenheimMicrocopy.VIOLATIONS
                .of("watched_thing_asked_from").withArg("servers", String.join(", ", CheckRounds.askerNames())));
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

    /**
     * Gives a thing that reports in its rhythm where none was sent, the form's own opening one (every day), and takes
     * the rhythm from a thing of another kind, which reads none.
     */
    private static void defaulted(@NonNull Map<String, Object> values) {
        String rhythm = WatchedThingModel.RHYTHM_MINUTES.getInputName();
        if (!CheckKinds.REPORTS_IN.token().equals(text(values.get(WatchedThingModel.KIND.getInputName())))) {
            values.put(rhythm, null);
        } else if (values.get(rhythm) == null) {
            values.put(rhythm, ReportsInCheck.DEFAULT_RHYTHM);
        }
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
