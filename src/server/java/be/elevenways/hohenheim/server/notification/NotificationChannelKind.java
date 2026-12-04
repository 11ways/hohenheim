package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.WordedKind;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.notifications.NotificationRecipient;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * How a notification channel sends its alerts (a webhook, an email), registered in {@link NotificationChannelKinds}:
 * a channel row stores its kind's {@link #token} and the fields the kind {@link #settings declares}.
 *
 * AIDEV-NOTE: a growing vocabulary, so an interface and a registry; the channel form shows a kind's settings only
 * while it is chosen, and the save asks the chosen kind to {@link #judge} the row. A stored token no member answers
 * sends nothing ({@link Alerts#recipientFor}): fail closed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface NotificationChannelKind extends WordedKind {

    /** @return the stored {@code kind} column value: the id's path ({@code webhook}, {@code mail}) */
    default @NonNull String token() {
        return this.typeId().getPath();
    }

    /** @return the channel model's fields this kind sends with, shown and judged only for it */
    @NonNull List<Field<?, ?>> settings();

    /**
     * Refuses a channel row this kind could not send to, by the field at fault.
     *
     * @throws Violations naming the field
     */
    void judge(@NonNull Row row);

    /** @return the recipient one channel row of this kind is, null (with a log line) when the row cannot be sent to */
    @Nullable NotificationRecipient recipientFor(@NonNull Row row);

    @Override
    default @NonNull HohenheimMicrocopy labelScope() {
        return HohenheimMicrocopy.NOTIFICATION_KIND;
    }

    @Override
    default @NonNull HohenheimMicrocopy descriptionScope() {
        return HohenheimMicrocopy.NOTIFICATION_KIND_DESCRIPTION;
    }

    @Override
    default @Nullable Schema getSchema() {
        return null;
    }
}
