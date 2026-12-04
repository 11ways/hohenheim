package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Locale;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.AdHocRecipient;
import be.elevenways.zenit.notifications.NotificationRecipient;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The registry of the ways a notification channel sends ({@link NotificationChannelKind}), and the two Hohenheim
 * ships: a webhook (Slack, Discord or generic JSON) and an email to one address through zenit-delivery's mail
 * transport.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class NotificationChannelKinds {

    public static final Registry<NotificationChannelKind> REGISTRY =
        Registry.autoLoaded(HohenheimIds.id("notification_channel_kind"));

    public static final NotificationChannelKind WEBHOOK = register(new Webhook());

    public static final NotificationChannelKind MAIL = register(new Mail());

    private NotificationChannelKinds() {
    }

    private static @NonNull NotificationChannelKind register(@NonNull NotificationChannelKind kind) {
        REGISTRY.add(kind.typeId(), NotificationChannelKinds.class, kind);
        return kind;
    }

    /** @return the kind a stored token names, null for none or one this build does not register */
    public static @Nullable NotificationChannelKind byToken(@Nullable String token) {
        for (NotificationChannelKind kind : REGISTRY) {
            if (kind.token().equals(token)) {
                return kind;
            }
        }
        return null;
    }

    /**
     * @return the kind of one channel row, a row without one being a webhook as every channel made before mail was;
     *         null for a kind this build does not register
     */
    public static @Nullable NotificationChannelKind of(@NonNull Row channel) {
        String token = channel.get(NotificationChannelModel.KIND);
        return token == null || token.isBlank() ? WEBHOOK : byToken(token);
    }

    /** A webhook: the alert posted as JSON to a URL, shaped for Slack, Discord or a generic receiver. */
    static final class Webhook implements NotificationChannelKind {

        private static final Identifier ID = HohenheimIds.id(NotificationChannelModel.KIND_WEBHOOK);

        private static final Pattern DISCORD_WEBHOOK = Pattern.compile("/api/webhooks/([^/]+)/([^/?#]+)");

        @Override public @NonNull Identifier typeId() { return ID; }

        @Override public @NonNull String getDisplayName() { return "Webhook"; }

        @Override
        public @NonNull List<Field<?, ?>> settings() {
            return List.of(NotificationChannelModel.FORMAT, NotificationChannelModel.URL);
        }

        @Override
        public void judge(@NonNull Row row) {
            // A BLANK url is the field's own Required rule to refuse; a scheme rule for an empty box only ever told
            // the operator the wrong thing.
            String url = trimmed(row.get(NotificationChannelModel.URL));
            if (!url.isEmpty() && !(url.startsWith("http://") || url.startsWith("https://"))) {
                throw Violations.ofField(NotificationChannelModel.URL.getName(), null,
                    HohenheimMicrocopy.VIOLATIONS.of("url_scheme"));
            }
        }

        /**
         * Slack and Discord URLs become DSN-shaped CHAT routes (each names its own transport), a generic URL a plain
         * WEBHOOK route delivered by the configured webhook chain.
         *
         * AIDEV-NOTE: a format outside the vocabulary is refused, never posted as generic JSON to a receiver expecting
         * something else while the operator saw a queued alert either way.
         */
        @Override
        public @Nullable NotificationRecipient recipientFor(@NonNull Row row) {
            String name = row.get(NotificationChannelModel.NAME);
            String format = row.get(NotificationChannelModel.FORMAT);
            String url = row.get(NotificationChannelModel.URL);
            if (url == null || url.isBlank() || format == null) {
                Alerts.slogUnmappable(name, format, "missing url or format");
                return null;
            }
            switch (format) {
                case NotificationChannelModel.FORMAT_SLACK -> {
                    if (!url.startsWith("https://")) {
                        Alerts.slogUnmappable(name, format, "not an https webhook URL");
                        return null;
                    }
                    return new AdHocRecipient().route(DeliveryChannel.CHAT,
                        "slack://" + url.substring("https://".length())).setDisplayName(name);
                }
                case NotificationChannelModel.FORMAT_DISCORD -> {
                    Matcher matcher = DISCORD_WEBHOOK.matcher(url);
                    if (!matcher.find()) {
                        Alerts.slogUnmappable(name, format, "not a discord /api/webhooks/ID/TOKEN URL");
                        return null;
                    }
                    return new AdHocRecipient().route(DeliveryChannel.CHAT,
                        "discord://" + matcher.group(1) + "/" + matcher.group(2)).setDisplayName(name);
                }
                case NotificationChannelModel.FORMAT_GENERIC -> {
                    return AdHocRecipient.webhook(url).setDisplayName(name);
                }
                default -> {
                    Alerts.slogUnmappable(name, format, "unknown channel format");
                    return null;
                }
            }
        }
    }

    /**
     * An email to one address, through the installation's mail transport ({@code delivery.channels.mail}), its words
     * in the channel's language or the default content locale.
     */
    static final class Mail implements NotificationChannelKind {

        private static final Identifier ID = HohenheimIds.id(NotificationChannelModel.KIND_MAIL);

        @Override public @NonNull Identifier typeId() { return ID; }

        @Override public @NonNull String getDisplayName() { return "Email"; }

        @Override
        public @NonNull List<Field<?, ?>> settings() {
            return List.of(NotificationChannelModel.ADDRESS, NotificationChannelModel.LOCALE);
        }

        @Override
        public void judge(@NonNull Row row) {
            // A missing or malformed address is the field's own rules to refuse (requiredFor, Email).
            String address = trimmed(row.get(NotificationChannelModel.ADDRESS));
            row.set(NotificationChannelModel.ADDRESS, address.isEmpty() ? null : address);
            String tag = trimmed(row.get(NotificationChannelModel.LOCALE));
            if (tag.isEmpty()) {
                row.set(NotificationChannelModel.LOCALE, null);
            } else if (ContentLocales.get().stream().noneMatch(locale -> locale.tag().equals(tag))) {
                throw Violations.ofField(NotificationChannelModel.LOCALE.getName(), tag,
                    HohenheimMicrocopy.VIOLATIONS.of("notification_locale").withArg("locale", tag));
            }
        }

        @Override
        public @Nullable NotificationRecipient recipientFor(@NonNull Row row) {
            String name = row.get(NotificationChannelModel.NAME);
            String address = row.get(NotificationChannelModel.ADDRESS);
            if (address == null || address.isBlank()) {
                Alerts.slogUnmappable(name, this.token(), "missing address");
                return null;
            }
            String tag = row.get(NotificationChannelModel.LOCALE);
            return AdHocRecipient.mail(address).setDisplayName(name)
                .setLocale(tag == null || tag.isBlank() ? null : Locale.of(tag));
        }
    }
}
