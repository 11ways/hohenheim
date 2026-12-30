package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * What is not known now about an app whose record claims it runs or starts, in the words every read says instead of
 * that claim: the app list, the app's page and the assistant tools.
 *
 * AIDEV-NOTE: an unread state is neither up nor down, so a doubt never changes the record and nothing is stopped,
 * started or given up because of one.
 *
 * @param headline the state in a few words, for a list and a title
 * @param read     the state as a tool's status line says it
 * @param detail   why, and what happens meanwhile
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record StatusDoubt(@NonNull Microcopy headline, @NonNull Microcopy read, @NonNull Microcopy detail) {

    /**
     * @param runtime   the row whose status speaks for the app's workload
     * @param server    the server it runs on, asked only for a record that claims a workload; null when it is gone
     * @param delegated whether the reader is a tenant, who is told of a server and not of what runs on it
     * @return the doubt, null when the record's status is said as it stands
     */
    public static @Nullable StatusDoubt of(@NonNull Row runtime, @NonNull Supplier<@Nullable Row> server,
                                           boolean delegated) {
        Object status = runtime.get(InstanceModel.STATUS);
        if (!InstanceModel.STATUS_RUNNING.equals(status) && !InstanceModel.STATUS_STARTING.equals(status)) {
            return null;
        }
        Row host = server.get();
        if (host != null && serverUnread(runtime, host)) {
            return ofServer(host, delegated);
        }
        StatusDoubt waiting = DatabaseWaits.doubtOf(runtime, delegated);
        if (waiting != null) {
            return waiting;
        }
        if (InstanceStatusReconciler.comingBack(runtime)) {
            return new StatusDoubt(HohenheimMicrocopy.APP_HEALTH.of("coming_back"),
                HohenheimMicrocopy.APP_HEALTH.of("read_coming_back"),
                HohenheimMicrocopy.APP_HEALTH.of("coming_back_detail"));
        }
        if (InstanceStatusReconciler.startUnconfirmed(runtime)) {
            return new StatusDoubt(HohenheimMicrocopy.APP_HEALTH.of("start_unconfirmed"),
                HohenheimMicrocopy.APP_HEALTH.of("read_start_unconfirmed"),
                HohenheimMicrocopy.APP_HEALTH.of("start_unconfirmed_detail"));
        }
        return null;
    }

    /** The doubt about every app of a server Hohenheim cannot ask: kept out of it, and why, or met by no answer. */
    private static @NonNull StatusDoubt ofServer(@NonNull Row server, boolean delegated) {
        Instant since = server.get(HostModel.UNANSWERED_SINCE);
        String failure = server.get(HostModel.LAST_ERROR_KIND);
        if (HostProbe.FailureKind.keepsOut(failure)) {
            String reader = delegated ? "tenant" : "operator";
            Microcopy reason = HostProbe.FailureKind.labelOf(failure);
            return new StatusDoubt(
                HohenheimMicrocopy.APP_HEALTH.of("server_not_entered").withArg("reader", reader)
                    .withArg("since", since).withArg("reason", reason),
                HohenheimMicrocopy.APP_HEALTH.of("read_server_not_entered").withArg("reader", reader)
                    .withArg("since", since).withArg("reason", reason),
                HohenheimMicrocopy.APP_HEALTH.of("server_not_entered_detail"));
        }
        String daemon = delegated ? "server" : HostModel.isIncus(server) ? "incus" : "docker";
        return new StatusDoubt(
            HohenheimMicrocopy.APP_HEALTH.of("server_silent").withArg("daemon", daemon).withArg("since", since),
            HohenheimMicrocopy.APP_HEALTH.of("read_server_silent").withArg("daemon", daemon).withArg("since", since),
            HohenheimMicrocopy.APP_HEALTH.of("server_silent_detail"));
    }

    /**
     * Whether Hohenheim could not ask the server since something was last read of or done to this workload. One it
     * answered for later (a start just now) is no longer in doubt, though the server's own record is still to follow.
     */
    public static boolean serverUnread(@NonNull Row runtime, @NonNull Row server) {
        Instant since = server.get(HostModel.UNANSWERED_SINCE);
        return since != null && !answeredAfter(runtime, InstanceModel.STATUS_OBSERVED_AT, since)
            && !answeredAfter(runtime, InstanceModel.STARTED_AT, since);
    }

    /** @return whether the moment stored in the field is after {@code since}; false for a row read without it */
    static boolean answeredAfter(@NonNull Row runtime, @NonNull DateTimeField field, @NonNull Instant since) {
        Instant at = runtime.has(field.getName()) ? runtime.get(field) : null;
        return at != null && at.isAfter(since);
    }
}
