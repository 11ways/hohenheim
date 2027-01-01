package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.server.PermissionHolders;
import be.elevenways.zenit.notifications.AdHocRecipient;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.NotificationRecipient;
import be.elevenways.zenit.delivery.DeliveryTexts;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.delivery.server.DeliveryOutcome;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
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
        return send(event, heardAs, about, subject, message, null);
    }

    private static int send(@NonNull NotificationEvents event, @NonNull Set<NotificationEvents> heardAs,
                            @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message,
                            @Nullable String url) {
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
        return sendTo(recipients, event, about, subject, message, url);
    }

    /** {@link #trySendOf(Collection, NotificationEvents, String, Microcopy, Microcopy)} about one linked server itself. */
    public static int trySendOf(@NonNull Row server, @NonNull NotificationEvents event, @NonNull Microcopy subject,
                                @Nullable Microcopy message) {
        return trySendOf(List.of(server), event, about(LinkedServerModel.MODEL_ID, server.get(LinkedServerModel.ID)),
            subject, message);
    }

    /**
     * An alert naming linked servers, told to whom each of them is shown: every administrator and channel where none
     * is kept, else the administrators among the people of every kept one alone, never a channel others read. The
     * inbox item is keyed on the servers too, so that it goes from who no longer sees one of them.
     *
     * @return the number of deliveries queued, or -1 when queueing itself failed (logged)
     */
    public static int trySendOf(@NonNull Collection<Row> servers, @NonNull NotificationEvents event,
                                @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message) {
        return trySendOf(servers, event, about, subject, message, null);
    }

    /** {@link #trySendOf(Collection, NotificationEvents, String, Microcopy, Microcopy)} with the page the alert opens. */
    public static int trySendOf(@NonNull Collection<Row> servers, @NonNull NotificationEvents event,
                                @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message,
                                @Nullable String url) {
        try {
            StringJoiner keyed = new StringJoiner(":").add(about);
            servers.stream().map(server -> String.valueOf((Object) server.get(LinkedServerModel.ID)))
                .filter(id -> !about.contains(id)).sorted().forEach(keyed::add);
            Set<UUID> people = null;
            for (Set<UUID> its : ServerSight.peopleOf(List.copyOf(servers)).values()) {
                if (people == null) {
                    people = new HashSet<>(its);
                } else {
                    people.retainAll(its);
                }
            }
            return people == null ? send(event, Set.of(), keyed.toString(), subject, message, url)
                : sendTo(administrators(people), event, keyed.toString(), subject, message, url);
        } catch (RuntimeException failed) {
            Blast.log("ALERT: could not queue the", event.token(), "notification -", failed.getMessage());
            return -1;
        }
    }

    /**
     * Tells people, in their own inbox alone, that who sees a linked server changed. Each change is an item of its own:
     * it never counts up in an earlier one, and stays with who no longer sees the server.
     */
    public static void tellPeopleOf(@NonNull Row server, @NonNull Set<UUID> people, @NonNull Microcopy subject,
                                    @Nullable Microcopy message) {
        sendTo(people.stream().map(Alerts::inboxOf).toList(), NotificationEvents.LINKED_SERVER_PEOPLE,
            about(LinkedServerModel.MODEL_ID, server.get(LinkedServerModel.ID)) + ":" + UUID.randomUUID(), subject,
            message);
    }

    /**
     * Takes what was said of a linked server, itself or beside something else (an app that moved there), out of the
     * inbox of who no longer sees it, what they had saved included: saving outlives what an alert told, never the
     * right to know of it. The news that who sees it changed stays.
     */
    public static void takeBackOf(@NonNull Row server, @NonNull Set<UUID> people) {
        String news = AlertNotification.repeatKey(NotificationEvents.LINKED_SERVER_PEOPLE.token(), "");
        NotificationInboxModel inbox = Models.get(NotificationInboxModel.class);
        for (UUID person : people) {
            Criteria theirs = NotificationInboxModel.RECIPIENT.eq(NotificationInboxOwners.userKey(person));
            List<Integer> naming = inbox.find().noCache().where(theirs)
                .and(NotificationInboxModel.REPEAT_KEY.contains(server.get(LinkedServerModel.ID).toString())).all().stream()
                .filter(item -> !item.get(NotificationInboxModel.REPEAT_KEY).startsWith(news))
                .map(item -> item.get(NotificationInboxModel.ID)).toList();
            if (!naming.isEmpty()) {
                inbox.find().where(theirs).and(NotificationInboxModel.ID.in(naming)).delete();
            }
        }
    }

    /**
     * Tells chosen people, in their own inbox alone, of something that is theirs and not every administrator's.
     *
     * @return the number of deliveries queued, or -1 when queueing itself failed (logged)
     */
    public static int tryTell(@NonNull Set<UUID> people, @NonNull NotificationEvents event, @NonNull String about,
                              @NonNull Microcopy subject, @Nullable Microcopy message) {
        try {
            return sendTo(people.stream().map(Alerts::inboxOf).toList(), event, about, subject, message);
        } catch (RuntimeException failed) {
            Blast.log("ALERT: could not queue the", event.token(), "notification -", failed.getMessage());
            return -1;
        }
    }

    private static @NonNull NotificationRecipient inboxOf(@NonNull UUID person) {
        return new AdHocRecipient().route(DeliveryChannel.INBOX, NotificationInboxOwners.userKey(person));
    }

    private static int sendTo(@NonNull List<NotificationRecipient> recipients, @NonNull NotificationEvents event,
                              @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message) {
        return sendTo(recipients, event, about, subject, message, null);
    }

    private static int sendTo(@NonNull List<NotificationRecipient> recipients, @NonNull NotificationEvents event,
                              @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message,
                              @Nullable String url) {
        AlertNotification notification = new AlertNotification(event.token(), about, subject, message, url);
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
        return trySend(event, heardAs, about, subject, message, null);
    }

    /** {@link #trySend(NotificationEvents, String, Microcopy, Microcopy)} with the panel's page the alert opens. */
    public static int trySend(@NonNull NotificationEvents event, @NonNull String about, @NonNull Microcopy subject,
                              @Nullable Microcopy message, @NonNull String url) {
        return trySend(event, Set.of(), about, subject, message, url);
    }

    private static int trySend(@NonNull NotificationEvents event, @NonNull Set<NotificationEvents> heardAs,
                               @NonNull String about, @NonNull Microcopy subject, @Nullable Microcopy message,
                               @Nullable String url) {
        try {
            return send(event, heardAs, about, subject, message, url);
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
        return administrators(null);
    }

    /** @param among the only accounts told, null for every administrator */
    private static @NonNull List<NotificationRecipient> administrators(@Nullable Set<UUID> among) {
        List<NotificationRecipient> recipients = new ArrayList<>();

        try {
            for (UUID id : PermissionHolders.userIdsHolding(HohenheimSources.ADMIN_ACCESS)) {
                if (among != null && !among.contains(id)) {
                    continue;
                }
                recipients.add(inboxOf(id));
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
    public static boolean testChannel(@NonNull Row row, @NonNull Microcopy subject, @Nullable Microcopy message) {
        return testChannelOutcome(row, subject, message).sent();
    }

    /**
     * The reason-carrying form of {@link #testChannel}, so the CMS test button
     * can name the failure instead of only reporting one.
     */
    public static @NonNull DeliveryOutcome testChannelOutcome(@NonNull Row row, @NonNull Microcopy subject,
                                                            @Nullable Microcopy message) {
        NotificationRecipient recipient = recipientFor(row);

        if (recipient == null) {
            return DeliveryOutcome.failed("Channel row has no usable destination for its kind");
        }
        return Notifications.notifyNowWithReason(new AlertNotification("test", about(NotificationChannelModel.MODEL_ID,
                row.get(NotificationChannelModel.ID)), subject, message, null), recipient);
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
