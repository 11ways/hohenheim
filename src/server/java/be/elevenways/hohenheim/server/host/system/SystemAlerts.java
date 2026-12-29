package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.function.Predicate;

/**
 * What of a server's updates somebody has to know, each told once when it starts and once when it is over.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SystemAlerts {

    /** An install went wrong, or the package database is not whole. */
    UNWELL("unwell", SystemSummary::unwell, NotificationEvents.SYSTEM_UPDATE_FAILED,
        NotificationEvents.SYSTEM_UPDATE_WORKS),
    /** Its security updates wait longer than three nights should need. */
    OVERDUE("overdue", SystemSummary::securityOverdue, NotificationEvents.SECURITY_UPDATES_WAIT,
        NotificationEvents.SECURITY_UPDATES_IN),
    /** It needs a restart. */
    RESTART("restart", SystemSummary::restart, NotificationEvents.RESTART_NEEDED, NotificationEvents.RESTART_DONE);

    private final String key;
    private final Predicate<SystemSummary> is;
    private final NotificationEvents entered;
    private final NotificationEvents cleared;

    SystemAlerts(@NonNull String key, @NonNull Predicate<SystemSummary> is, @NonNull NotificationEvents entered,
                 @NonNull NotificationEvents cleared) {
        this.key = key;
        this.is = is;
        this.entered = entered;
        this.cleared = cleared;
    }

    /** @return its key, which its words and its latch carry */
    public @NonNull String key() {
        return this.key;
    }

    /** @return whether it is so of a server */
    public boolean of(@NonNull SystemSummary summary) {
        return this.is.test(summary);
    }

    private enum Judged implements HostAlerts.Judged {
        FINE,
        TROUBLE;

        @Override
        public @NonNull String token() {
            return this == FINE ? "fine" : "trouble";
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return this == FINE ? null : AttentionSeverity.WARNING;
        }

        static @NonNull Judged ofToken(@NonNull String token) {
            return FINE.token().equals(token) ? FINE : TROUBLE;
        }
    }

    /** Moves the server's three latches to what its newest reading found. */
    static void judge(@NonNull Row server, @NonNull String name, @NonNull SystemSummary summary) {
        HostAlerts.Latches latches = HostAlerts.of(server);
        for (SystemAlerts alert : values()) {
            String subject = "system:" + alert.key;
            latches.judge(subject, alert.of(summary) ? Judged.TROUBLE : Judged.FINE, Judged::ofToken,
                Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID) + "/" + subject),
                () -> new HostAlerts.Alarm(alert.entered, alert.words("subject", name, summary),
                    alert.words("body", name, summary)),
                () -> new HostAlerts.Alarm(alert.cleared, alert.words("cleared", name, summary), null));
        }
    }

    private @NonNull Microcopy words(@NonNull String part, @NonNull String name, @NonNull SystemSummary summary) {
        return HohenheimMicrocopy.ALERT.of("system_" + this.key + "_" + part).withArg("host", name)
            .withArg("count", summary.security());
    }
}
