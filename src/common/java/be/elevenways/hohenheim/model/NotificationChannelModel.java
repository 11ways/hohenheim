package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.validation.Validator;
import be.elevenways.zenit.common.validation.validator.Email;
import be.elevenways.zenit.common.validation.validator.Required;
import be.elevenways.zenit.common.validation.validator.When;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A delivery target for platform notifications. {@code kind} is how it sends (the server's NotificationChannelKinds:
 * {@code webhook} or {@code mail}); a webhook's {@code format} shapes the JSON body for the receiver ({@code slack},
 * {@code discord}, or {@code generic}) posted to its {@code url}, a mail channel writes to its {@code address} in its
 * {@code locale}. Slack and Discord both accept incoming-webhook URLs.
 *
 * AIDEV-NOTE: a kind's own fields are required only on a channel of that kind ({@link #requiredFor}), never always:
 * a mail channel has no url. The rule judges the kind beside it, so the form names every missing field at once.
 */
public class NotificationChannelModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("notification_channel");
    /** The notification channel model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<NotificationChannelModel> REF = ModelRef.of(NotificationChannelModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a notification channel is named by in an assistant's tools: "NC12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "NC"));

    /** {@link #KIND} value for HTTP webhook delivery, the kind of every channel made before mail existed. */
    public static final String KIND_WEBHOOK = "webhook";

    /** {@link #KIND} value for an email to one {@link #ADDRESS}. */
    public static final String KIND_MAIL = "mail";

    /** {@link #FORMAT} values shaping the JSON body for the receiver. */
    public static final String FORMAT_SLACK = "slack";
    public static final String FORMAT_DISCORD = "discord";
    public static final String FORMAT_GENERIC = "generic";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("notification_channel_name")).build());
    public static final StringField KIND = SCHEMA.addField(StringField.builder().name("kind")
        .defaultValue(KIND_WEBHOOK)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("channel_kind"))
        .help(HohenheimMicrocopy.HELP.of("notification_channel_kind")).build());
    public static final EnumField FORMAT = SCHEMA.addField(EnumField.builder("format")
        .value(FORMAT_SLACK, v -> v.displayName("Slack")
            .label(HohenheimMicrocopy.NOTIFICATION_FORMAT.of(FORMAT_SLACK)).icon("message").color(ColorHue.PURPLE))
        .value(FORMAT_DISCORD, v -> v.displayName("Discord")
            .label(HohenheimMicrocopy.NOTIFICATION_FORMAT.of(FORMAT_DISCORD)).icon("comments").color(ColorHue.INDIGO))
        .value(FORMAT_GENERIC, v -> v.displayName("Generic JSON")
            .label(HohenheimMicrocopy.NOTIFICATION_FORMAT.of(FORMAT_GENERIC)).icon("code").color(ColorHue.GRAY))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("format"))
        .validator(requiredFor(KIND_WEBHOOK))
        .help(HohenheimMicrocopy.HELP.of("notification_channel_format"))
        .build());
    // The webhook URL is a bearer capability (Slack/Discord embed the token in the path).
    public static final StringField URL = SCHEMA.addField(
        StringField.builder().name("url").secret().encrypted()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("url"))
            .validator(requiredFor(KIND_WEBHOOK))
            .help(HohenheimMicrocopy.HELP.of("notification_channel_url")).build());
    // Subscribed event tokens; empty/null = receive every event, which the help text says
    // out loud -- an empty picker otherwise reads as "subscribed to nothing".
    public static final ListField<String> EVENTS = SCHEMA.addField(
        ListField.<String>builder(StringField.builder().name("event").build()).name("events")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("events"))
            .help(HohenheimMicrocopy.HELP.of("notification_events")).build());
    /** The address a mail channel writes to. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("channel_address"))
        .validator(requiredFor(KIND_MAIL)).validator(Email.instance())
        .help(HohenheimMicrocopy.HELP.of("notification_channel_address")).build());
    /** The language a mail channel's alerts are written in, a content locale's tag; empty for the default one. */
    public static final StringField LOCALE = SCHEMA.addField(StringField.builder().name("locale")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("channel_locale"))
        .help(HohenheimMicrocopy.HELP.of("notification_channel_locale")).build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());


    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("notification channel", "notification channels", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("meldingskanaal", "meldingskanalen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "NotificationChannel"; }

    @Override
    public String getTableName() { return "notification_channels"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());

    /** @return a Required judged only on a channel that sends by {@code kind}, a row without a kind being a webhook */
    private static @NonNull Validator<Object> requiredFor(@NonNull String kind) {
        return When.of((value, context) -> {
            Object stored = context.sibling(KIND.getName());
            String sends = stored == null || stored.toString().isBlank() ? KIND_WEBHOOK : stored.toString();
            return kind.equals(sends);
        }, Required.instance());
    }
}
