package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationChannelKind;
import be.elevenways.hohenheim.server.notification.NotificationChannelKinds;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.Locale;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.ui.Languages;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.RowSave;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldFormEntryDefaults;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.forms.common.edit.CheckMatrix;
import be.elevenways.zenit.delivery.server.DeliveryOutcome;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.routing.RouteLocales;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The notification channels' parts (a webhook to Slack, Discord or generic JSON, or an email) and their test send.
 *
 * AIDEV-NOTE: the before-save hook asks the row's kind ({@link NotificationChannelKinds}) to judge it, a row without
 * one being a webhook as every channel made before mail was, and judges the event vocabulary, over the row the form
 * applied, so a one-cell rename reads the STORED url rather than refusing a field the operator never touched.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class NotificationChannelParts {

    /** The virtual column holding the subscribed events, and the name's subtext. */
    static final String EVENTS_COLUMN = "events";

    private static final SubjectType<Row> SUBJECT = SubjectType.record(NotificationChannelModel.REF);

    /**
     * The events a channel gets, offered from the vocabulary itself so an event cannot exist and be unofferable: the
     * panel's form and the writes an assistant calls take this one entry.
     */
    private static final FormEntry EVENTS_ENTRY = Array.of(NotificationChannelModel.EVENTS,
            NotificationChannelModel.EVENTS.getItemField())
        .options(OptionSource.of(eventOptions()))
        .build();

    /**
     * How the channel sends, offered from the kinds' registry; the form shows each kind's own fields only while it is
     * chosen. Clearable, so an empty create names every missing field at once rather than stopping at coercion.
     */
    private static final FormEntry KIND_ENTRY = Select.of(NotificationChannelModel.KIND)
        .options(OptionSource.supplied(NotificationChannelParts::kindOptions))
        .clearable(true)
        .build();

    /** The language a mail channel writes in, offered from the installation's content locales. */
    private static final FormEntry LOCALE_ENTRY = Select.of(NotificationChannelModel.LOCALE)
        .options(OptionSource.supplied(NotificationChannelParts::localeOptions))
        .clearable(true)
        .build();

    /** A channel's create and change, through the channels list's own form and its before-save judgement. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("notification_channel",
            NotificationChannelModel.MODEL_ID, SUBJECT, NotificationChannelModel.ID, HohenheimSlugs.NOTIFICATIONS)
        .settings(List.of(NotificationChannelModel.NAME))
        .setting(KIND_ENTRY, NotificationChannelModel.KIND)
        .byWord(NotificationChannelModel.FORMAT)
        .settings(List.of(NotificationChannelModel.URL, NotificationChannelModel.ADDRESS))
        .setting(LOCALE_ENTRY, NotificationChannelModel.LOCALE)
        .setting(EVENTS_ENTRY, NotificationChannelModel.EVENTS)
        .build();

    /** A channel's delete, through the channels list's own Delete; its alerts stop silently. */
    public static final Operation<Row, Void, Integer> DELETE = PanelRecordWrites.deletion("notification_channel",
        SUBJECT, HohenheimSlugs.NOTIFICATIONS);

    /** Sends a test message through one channel; the outcome says whether it was delivered or only handed off. */
    public static final Operation<Row, Void, DeliveryOutcome> TEST = Operation.declare(HohenheimIds.id("test_channel"))
        .happened(OperationSentences.of("test_channel"))
        .label(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("test_channel_description"))
        .icon(Icon.of("paper-plane"))
        .one(SUBJECT)
        .verb(HohenheimVerbs.TEST)
        .gate(OperationGate.open())
        .result(DeliveryOutcome.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(TEST).handle(call -> {
            Row row = call.subject();
            // Outbound copy has no requesting user to follow: it speaks the server's default locale, like every
            // other alert.
            LocaleChain locales = LocaleChain.of(RouteLocales.get().getDefaultLocale());
            DeliveryOutcome outcome = Alerts.testChannelOutcome(row,
                HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_subject")
                    .resolve(locales, Zenit.getMessageResolver()),
                HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_body")
                    .resolve(locales, Zenit.getMessageResolver()));
            History.event(Models.get(NotificationChannelModel.class), row.get(NotificationChannelModel.ID),
                Change.fact(HohenheimActivityAction.TESTED));
            return outcome;
        });
    }

    /** The grid's input name: per channel id, the event tokens it receives. */
    static final String ROUTES = "routes";

    /** Which events reach which channel, for every channel at once, per channel id: the Notifications page's grid. */
    public record Routes(@NonNull Map<String, List<String>> routes) {
    }

    private static final FormSpec ROUTES_FORM = FormSpec.builder()
        .add(CheckMatrix.of(ROUTES)
            .label(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("routes"))
            .choiceHeading(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("event"))
            .choices(eventOptions())
            .keys(OptionSource.dynamic(NotificationChannelParts::channelOptions))
            .build())
        .build();

    /**
     * Saves which events reach which channel for every channel the grid drew; a channel with every event checked
     * stores the empty list, which also takes the events a later build adds.
     */
    public static final Operation<Void, Routes, Integer> ROUTE_EVENTS =
        Operation.declare(HohenheimIds.id("route_notification_events"))
            .happened(OperationSentences.of("route_notification_events"))
            .label(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("route_events"))
            .icon(Icon.of("route"))
            .noSubject()
            .notForAssistants("its grid names every channel by its stored number, not a code; its tool comes once"
                + " the grid names channels by their codes")
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(ROUTES_FORM, Routes.class, values -> new Routes(routesOf(values.get(ROUTES)))))
            .result(Integer.class)
            .command(CmsCommands.TRANSACTIONAL)
            .register();

    static {
        OperationHandlers.attach(ROUTE_EVENTS).handle(call -> {
            NotificationChannelModel model = Models.get(NotificationChannelModel.class);
            int changed = 0;
            for (Map.Entry<String, List<String>> route : Objects.requireNonNull(call.input()).routes().entrySet()) {
                Integer id = RawValues.positiveInt(route.getKey());
                Row channel = id == null ? null : model.findById(id);
                if (channel == null) {
                    throw Violations.ofField(ROUTES, route.getKey(),
                        HohenheimMicrocopy.VIOLATIONS.of("notification_channel_unknown"));
                }
                List<String> events = route.getValue().size() == NotificationEvents.values().length
                    ? List.of() : route.getValue();
                if (!events.equals(storedEvents(channel))) {
                    channel.set(NotificationChannelModel.EVENTS, events);
                    model.save(channel);
                    changed++;
                }
            }
            return changed;
        });
    }

    private NotificationChannelParts() {
    }

    /** @return every event of the vocabulary as an option, under its own label */
    private static @NonNull List<FieldOption<String>> eventOptions() {
        return Arrays.stream(NotificationEvents.values())
            .map(event -> FieldOption.of(event.token(), event.label()))
            .toList();
    }

    /** @return every registered channel kind as an option, under its own label and description */
    private static @NonNull List<FieldOption<String>> kindOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (NotificationChannelKind kind : NotificationChannelKinds.REGISTRY) {
            options.add(FieldOption.of(kind.token(), kind.getLabel()).withDescription(kind.getDescription()));
        }
        return options;
    }

    /** @return every content locale as an option, by its language's name */
    private static @NonNull List<FieldOption<String>> localeOptions() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Locale locale : ContentLocales.get()) {
            options.add(FieldOption.of(locale.tag(), Languages.name(locale.tag())));
        }
        return options;
    }
    /** The grid opens on what each channel receives now: every event for a channel that stores none. */
    private static @NonNull Map<String, Object> currentRoutes() {
        Map<String, Object> routes = new LinkedHashMap<>();
        for (Row channel : channels()) {
            List<String> stored = storedEvents(channel);
            routes.put(String.valueOf((Object) channel.get(NotificationChannelModel.ID)),
                stored.isEmpty() ? NotificationEvents.ALL : stored);
        }
        return Map.of(ROUTES, routes);
    }

    /** The grid's columns: every channel by name, the reader being an operator (the operation's gate). */
    private static @NonNull List<FieldOption<String>> channelOptions(@NonNull EditContext context) {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row channel : channels()) {
            options.add(FieldOption.of(String.valueOf((Object) channel.get(NotificationChannelModel.ID)),
                Microcopy.literal(Objects.toString(channel.get(NotificationChannelModel.NAME), ""))));
        }
        return options;
    }

    private static @NonNull List<Row> channels() {
        return Models.get(NotificationChannelModel.class).find()
            .orderBy(NotificationChannelModel.NAME, SortOrder.ASC).all();
    }

    private static @NonNull List<String> storedEvents(@NonNull Row channel) {
        List<String> events = channel.get(NotificationChannelModel.EVENTS);
        return events == null ? List.of() : events;
    }

    /** The grid's coerced value ({@code CheckMatrix}: channel id to its checked event tokens). */
    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, List<String>> routesOf(@Nullable Object coerced) {
        return coerced instanceof Map<?, ?> map ? (Map<String, List<String>>) map : Map.of();
    }

    /** @return the admin notification channel resource */
    public static @NonNull PanelResource<Row> admin() {
        // AIDEV-NOTE: an explicit spec, the kind beside the name: what an operator needs is HOW each channel sends and
        // WHAT it is subscribed to.
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NotificationChannelModel.NAME).filterable().subtext(EVENTS_COLUMN).build())
            .column(ColumnSpec.virtual(EVENTS_COLUMN,
                HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("events")).hidden().build())
            .column(ColumnSpec.fromField(NotificationChannelModel.KIND).filterable().build())
            .column(ColumnSpec.fromField(NotificationChannelModel.CREATED_AT).build())
            .filter(FilterSpec.leaf(NotificationChannelModel.NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(NotificationChannelModel.NAME)).build())
            .filter(FilterSpec.leaf(NotificationChannelModel.KIND, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(NotificationChannelModel.KIND)).build())
            .build();
        // AIDEV-NOTE: the format select is spelled out to keep it CLEARABLE: a non-clearable select refuses a blank AT
        // COERCION, which aborts the submit before validation, so an empty create form would name only the format. A
        // kind's fields show only while it is chosen and its judgement on save requires them.
        FormSpec.Builder spec = FormSpec.builder()
            .add(NotificationChannelModel.NAME)
            .add(KIND_ENTRY)
            .add(Select.of(NotificationChannelModel.FORMAT)
                .options(FieldFormEntryDefaults.enumOptionSource(NotificationChannelModel.FORMAT))
                .clearable(true)
                .build())
            .add(NotificationChannelModel.URL)
            .add(NotificationChannelModel.ADDRESS)
            .add(LOCALE_ENTRY)
            .add(EVENTS_ENTRY);
        for (NotificationChannelKind kind : NotificationChannelKinds.REGISTRY) {
            for (var field : kind.settings()) {
                spec.showWhen(field.getName(), NotificationChannelModel.KIND.getName(), kind.token());
            }
        }
        FormSpec form = spec.build();
        return PanelResource.builder(HohenheimIds.id("notification_channel"), HohenheimSlugs.NOTIFICATIONS, SUBJECT)
            .label(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("plural"))
            .recordLabel(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("singular"))
            .description(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("nav_hint"))
            .icon(Icon.of("bell"))
            // Listed inside the settings page's Notifications section (board Settings-Notifications), never a
            // sidebar row of its own: the channels carry alerts about this installation, not traffic.
            .showInNav(false)
            .standsUnder(SettingsPage.DEFAULT_SLUG)
            .reads(ResourceReads.rows())
            // The name only: the url is a bearer credential.
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).facets().ruleFilters()
                .search(NotificationChannelModel.NAME)
                .computed(Objects.requireNonNull(table.column(EVENTS_COLUMN)),
                    (channel, request) -> eventsOf(channel))
                .build())
            // The name only. FORMAT decides the payload shape a webhook receives, URL is the endpoint credential, and
            // an empty events list means RECEIVE EVERYTHING, which is also why there is no quick-add bar.
            .form(ResourceForm.<Row>of(form).inlineEditable(NotificationChannelModel.NAME).build())
            .writes(ResourceMutations.rows().create().update().delete()
                .beforeSave(NotificationChannelParts::stampAndValidate)
                .build())
            // A channel's delete has one consequence and it is silent: its events stop being delivered.
            .deleteConfirmation(DeleteConfirmation.of(DeleteConfirmation.body(
                HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("delete_confirm"))))
            .actions(List.of(PanelAction.<Row, DeliveryOutcome>places(TEST, ActionPlacement.ROW,
                    (request, outcome) -> testWords(Objects.requireNonNull(outcome, "a test answers")))
                .label(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test"))
                .icon(Icon.of("paper-plane"))
                .build(),
                // Which events go where, for every channel at once: a header button over the channels, its grid in a
                // sheet, since a grid of every event by every channel outgrows a dialog.
                PanelAction.<Row, Integer>places(ROUTE_EVENTS, ActionPlacement.HEADER,
                        (request, result) -> CmsActionResult.refreshWithToast(
                            HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("routes_saved")))
                    // The sheet is titled by the question it answers, explains the grid once and saves with Save.
                    .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("route_events"),
                        HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("routes_save"),
                        HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("routes_help"), ActionStyle.DEFAULT))
                    .inSheet()
                    .inputValues((none, request) -> currentRoutes())
                    .build()))
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    /**
     * The event summary under the name, each token through its own declared label; a token this build no longer
     * declares keeps its raw spelling. A channel taking most events names the few it skips instead.
     *
     * @return null when the channel takes every event (an empty subscription means "all")
     */
    private static @Nullable String eventsOf(@NonNull Row channel) {
        List<String> events = channel.get(NotificationChannelModel.EVENTS);
        if (events == null || events.isEmpty()) {
            return null;
        }
        List<String> skipped = new ArrayList<>();
        for (NotificationEvents event : NotificationEvents.values()) {
            if (!events.contains(event.token())) {
                skipped.add(labelOf(event.token()));
            }
        }
        if (skipped.size() * 2 < NotificationEvents.values().length && events.stream()
                .allMatch(token -> NotificationEvents.byToken(token) != null)) {
            return CmsSupport.resolvedText(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("events_except")
                .withArg("events", String.join(", ", skipped)));
        }
        List<String> labels = new ArrayList<>();
        for (String token : events) {
            labels.add(labelOf(token));
        }
        return String.join(", ", labels);
    }

    /** @return the event's declared label, or the raw token of one this build no longer declares */
    private static @NonNull String labelOf(@NonNull String token) {
        NotificationEvents event = NotificationEvents.byToken(token);
        String label = event == null ? null : CmsSupport.resolvedText(event.label());
        return label != null ? label : token;
    }

    /**
     * Stamps the webhook kind on a row without one, has the row's kind judge it, then judges the event vocabulary of
     * the row as it will be saved.
     */
    private static void stampAndValidate(@NonNull RowSave save) {
        Row row = save.row();
        if (trimmed(row.get(NotificationChannelModel.KIND)).isEmpty()) {
            row.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        }
        NotificationChannelKind kind = NotificationChannelKinds.of(row);
        if (kind == null) {
            String token = row.get(NotificationChannelModel.KIND);
            throw Violations.ofField(NotificationChannelModel.KIND.getName(), token,
                HohenheimMicrocopy.VIOLATIONS.of("notification_kind_unknown").withArg("kind", token));
        }
        kind.judge(row);
        // Only if sent: a write that leaves the events alone carries no key for them.
        String events = NotificationChannelModel.EVENTS.getName();
        if (save.values().containsKey(events) && save.values().get(events) instanceof List<?> sent) {
            for (Object event : sent) {
                if (!NotificationEvents.isKnown(String.valueOf(event))) {
                    throw Violations.ofField("events", event, HohenheimMicrocopy.VIOLATIONS.of("unknown_event")
                        .withArg("event", String.valueOf(event))
                        .withArg("valid", String.join(", ", NotificationEvents.ALL)));
                }
            }
        }
    }

    private static @NonNull CmsActionResult testWords(@NonNull DeliveryOutcome outcome) {
        return outcome.sent()
            ? CmsActionResult.refreshWithToast(testSucceeded(outcome))
            : CmsActionResult.errorToast(HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_failed")
                .withArg("reason", outcome.reasonOr(
                    HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_failed_unknown"))));
    }

    /**
     * The toast for a test send that went out, saying which of the two things happened.
     *
     * AIDEV-NOTE: {@code sent()} covers a relay HANDOFF too: "Test delivered" over a chain that only handed the
     * message to the notifications hub told the operator their channel works while the hub's own row could still
     * say it had no transport for it.
     */
    static @NonNull Microcopy testSucceeded(@NonNull DeliveryOutcome outcome) {
        return HohenheimMicrocopy.NOTIFICATION_CHANNEL.of(outcome.delivered() ? "test_ok" : "test_accepted");
    }
}
