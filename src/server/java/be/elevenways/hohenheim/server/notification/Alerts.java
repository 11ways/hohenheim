package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.server.PermissionHolders;
import be.elevenways.zenit.notifications.AdHocRecipient;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.NotificationRecipient;
import be.elevenways.zenit.delivery.DeliveryTexts;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.delivery.server.DeliveryOutcome;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Platform alerting on top of zenit-notifications: resolves the admin-managed
 * notification channels into recipients and hands delivery to the durable
 * outbox (retries and failure rows replace the old best-effort HTTP posts).
 *
 * @author  Jelle De Loecker
 * @since   0.2.0
 */
public final class Alerts {

    private Alerts() {
    }

    /** What an alert about the installation as a whole is about (a control-plane backup, a listener, a budget). */
    public static final String INSTALLATION = "installation";

    /**
     * How long something that answered must stay silent before its "stopped answering" alert is sent: an app's site
     * (SiteOutages) and a linked Hohenheim server (LinkedServers) alike.
     */
    public static final Duration DOWN_AFTER = Duration.ofMinutes(2);

    /**
     * @return what an alert about one record is about, the scope of its repeat key: the same record is the same
     *         subject whatever the alert says this time
     */
    public static @NonNull String about(@NonNull Identifier model, @NonNull Object id) {
        return model + "#" + id;
    }

    /**
     * Queue an alert for every administrator's panel inbox and every channel
     * subscribed to the event.
     *
     * AIDEV-NOTE: the inbox fanout is UNCONDITIONAL and needs no configured row. Every
     * production installation had zero notification_channels, so every alert took the
     * "reached nobody" branch and was discarded -- an alerting system that is silent
     * until an operator configures an external endpoint is an alerting system nobody
     * knows is off. The inbox is a LOCAL channel: no transport, no DSN, no credential.
     *
     * @param about   what the alert is about, never its wording ({@link #about}, {@link #INSTALLATION}): a repeat of
     *                the same event about the same subject folds into the inbox item the reader still holds
     * @param subject the headline, worded for a person
     * @param message what it means, with any technical detail (an error a daemon printed) after the words
     * @return the number of deliveries the alert was queued for, inbox included
     */
    public static int send(@NonNull NotificationEvents event, @NonNull String about, @NonNull Microcopy subject,
                           @Nullable Microcopy message) {
        return send(event, Set.of(), about, subject, message);
    }

    /**
     * {@link #send}, heard by a channel that takes the event or any of {@code heardAs} too.
     *
     * @param heardAs the events this alert also counts as for a channel's list (NotificationEvents#heardAs); the alert
     *                is still told and identified as {@code event}
     */
    public static int send(@NonNull NotificationEvents event, @NonNull Set<NotificationEvents> heardAs,
                           @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message) {
        AlertNotification notification = new AlertNotification(event.token(), about, subject, message);
        List<NotificationRecipient> recipients = new ArrayList<>(administrators());

        for (Row row : Models.get(NotificationChannelModel.class).find().all()) {
            if (!subscribes(row, event, heardAs)) {
                continue;
            }

            NotificationRecipient recipient = recipientFor(row);

            if (recipient == null) {
                continue;
            }
            recipients.add(recipient);
        }
        // AIDEV-NOTE: an alert's delivery rows and inbox items record at the level zenit-notifications declares for
        // its own models (OPTIONAL); Hohenheim no longer suppresses another module's writes.
        for (NotificationRecipient recipient : recipients) {
            Notifications.notify(notification, recipient);
        }
        int queued = recipients.size();

        if (queued == 0) {
            // An alert that reached nobody must not vanish silently: an operator
            // can otherwise believe alerting works while receiving nothing.
            Blast.slog("hohenheim.notification.undelivered", Map.of(
                "event", event.token(),
                "subject", String.valueOf(DeliveryTexts.plain(subject)),
                "reason", "no_recipients"));
        }
        return queued;
    }

    /**
     * {@link #send} that never throws.
     *
     * AIDEV-NOTE: THE shape for alerting from inside a failure path. Every such caller
     * used to wrap send in its own try/catch so a notifications failure could not swallow the
     * failure it was reporting; that is this method's whole job, done once.
     *
     * @return the number of deliveries queued, or -1 when queueing itself failed (logged)
     */
    public static int trySend(@NonNull NotificationEvents event, @NonNull String about, @NonNull Microcopy subject,
                              @Nullable Microcopy message) {
        return trySend(event, Set.of(), about, subject, message);
    }

    /** {@link #send(NotificationEvents, Set, String, Microcopy, Microcopy)} that never throws, as {@link #trySend}. */
    public static int trySend(@NonNull NotificationEvents event, @NonNull Set<NotificationEvents> heardAs,
                              @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message) {
        try {
            return send(event, heardAs, about, subject, message);
        } catch (RuntimeException failed) {
            Blast.log("ALERT: could not queue the", event.token(), "notification -",
                failed.getMessage());
            return -1;
        }
    }

    /**
     * The panel inbox of every enabled administrator, as notification recipients.
     *
     * A revoked or disabled account drops out on the next alert because the holder list
     * is read fresh; a boot without the auth tables degrades to no inbox recipients
     * rather than dropping the alert on the external channels too.
     *
     * @return one INBOX-routed recipient per administrator, never null
     */
    public static @NonNull List<NotificationRecipient> administrators() {
        List<NotificationRecipient> recipients = new ArrayList<>();

        try {
            for (UUID id : PermissionHolders.userIdsHolding(HohenheimSources.ADMIN_ACCESS)) {
                recipients.add(new AdHocRecipient()
                    .route(DeliveryChannel.INBOX, NotificationInboxOwners.userKey(id)));
            }
        } catch (Exception unavailable) {
            Blast.slog("hohenheim.notification.inbox_unavailable", Map.of(
                "reason", String.valueOf(unavailable.getMessage())));
            return List.of();
        }
        return recipients;
    }

    /**
     * Deliver a test alert to one channel inline.
     *
     * @return true when the delivery went out
     */
    public static boolean testChannel(@NonNull Row row, @NonNull String subject, @Nullable String message) {
        return testChannelOutcome(row, subject, message).sent();
    }

    /**
     * The reason-carrying form of {@link #testChannel}, so the CMS test button
     * can name the failure instead of only reporting one.
     */
    public static @NonNull DeliveryOutcome testChannelOutcome(@NonNull Row row, @NonNull String subject,
                                                            @Nullable String message) {
        NotificationRecipient recipient = recipientFor(row);

        if (recipient == null) {
            return DeliveryOutcome.failed("Channel row has no usable destination for its kind");
        }
        return Notifications.notifyNowWithReason(new AlertNotification("test", about(NotificationChannelModel.MODEL_ID,
                row.get(NotificationChannelModel.ID)), Microcopy.literal(subject),
            Microcopy.literalOrNull(message)), recipient);
    }

    private static boolean subscribes(@NonNull Row channel, @NonNull NotificationEvents event,
                                      @NonNull Set<NotificationEvents> heardAs) {
        List<String> events = channel.get(NotificationChannelModel.EVENTS);
        if (events == null || events.isEmpty() || events.contains(event.token())) {
            return true;
        }
        for (NotificationEvents also : heardAs) {
            if (events.contains(also.token())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Map a channel row onto a notification recipient through its kind ({@link NotificationChannelKinds}).
     *
     * @return null (with a slog) when the row's kind is unknown or the row cannot be sent to
     */
    public static @Nullable NotificationRecipient recipientFor(@NonNull Row row) {
        NotificationChannelKind kind = NotificationChannelKinds.of(row);
        if (kind == null) {
            slogUnmappable(row.get(NotificationChannelModel.NAME), row.get(NotificationChannelModel.KIND),
                "unknown channel kind");
            return null;
        }
        return kind.recipientFor(row);
    }

    /** Logs a channel row no recipient could be made of, and why. */
    static void slogUnmappable(@Nullable String name, @Nullable String format, @NonNull String reason) {
        Blast.slog("hohenheim.notification.unmappable_channel", Map.of(
            "channel", name != null ? name : "(unnamed)",
            "format", format != null ? format : "(none)",
            "reason", reason));
    }
}
