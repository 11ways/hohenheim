package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * THE alert-once latch of a server's watched states (its disk's fill, whether it answers, each storage pool and drive):
 * the last judged state of each subject ({@link HostAlertLatchModel}), moved by a conditional write, and the one alert
 * a move into or out of trouble sends.
 *
 * AIDEV-NOTE: a move alerts only when its writer's write won: the update finds the row still holding the state that
 * writer read (or the insert of a subject never judged finds no row), so a sweep and an operator's Check again that both
 * read "healthy" send one alert between them. A state alerts when its severity rises (healthy to degraded, a disk from
 * high to critical) and when it clears from one that had a severity; a move between two states of the same severity,
 * or down to a lower one that still has one, is stored and sends nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostAlerts {

    /** What the latch subject of a server's own reachability is called. */
    public static final String REACH = "reach";

    /** What the latch subject of a server's instance-data disk is called. */
    public static final String DISK = "disk";

    /** A state a latch stores: its token, and the severity an alert about it carries, null for none. */
    public interface Judged {

        /** @return the stored token */
        @NonNull String token();

        /** @return the severity of being in it, null for a state that is no trouble */
        @Nullable AttentionSeverity severity();
    }

    /**
     * One alert a won move sends.
     *
     * @param event   the event channels subscribe to
     * @param subject the headline
     * @param body    what it means, null for the headline alone
     */
    public record Alarm(@NonNull NotificationEvents event, @NonNull Microcopy subject, @Nullable Microcopy body) {
    }

    /** The latches of one server, read in one query and moved one subject at a time. */
    public static final class Latches {

        private final int serverId;
        private final Map<String, Row> rows;

        private Latches(int serverId, @NonNull Map<String, Row> rows) {
            this.serverId = serverId;
            this.rows = rows;
        }

        /** @return every subject latched under {@code prefix}, as stored */
        public @NonNull List<String> subjects(@NonNull String prefix) {
            List<String> subjects = new ArrayList<>();
            for (String subject : this.rows.keySet()) {
                if (subject.startsWith(prefix)) {
                    subjects.add(subject);
                }
            }
            return subjects;
        }

        /** @return the stored token of one subject's state, null for a subject never judged */
        public @Nullable String judged(@NonNull String subject) {
            Row stored = this.rows.get(subject);
            return stored == null ? null : stored.get(HostAlertLatchModel.JUDGED);
        }

        /**
         * Moves one subject to the state it is judged in now; the writer whose conditional write won sends
         * {@code entered} when its severity rose, or {@code cleared} when it has none any more.
         *
         * @param ofToken what a stored token names
         * @param about   what the alert is about ({@link Alerts#about})
         * @param entered the alert of entering trouble, null for a state that is never any
         * @param cleared the alert of leaving trouble, null for a subject that says nothing when it clears
         */
        public <S extends Judged> void judge(@NonNull String subject, @NonNull S is,
                                             @NonNull Function<String, S> ofToken, @NonNull String about,
                                             @Nullable Supplier<Alarm> entered, @Nullable Supplier<Alarm> cleared) {
            Row stored = this.rows.get(subject);
            String was = stored == null ? null : stored.get(HostAlertLatchModel.JUDGED);
            if (is.token().equals(was)) {
                return;
            }
            int before = rank(was == null ? null : ofToken.apply(was).severity());
            int after = rank(is.severity());
            Supplier<Alarm> alarm = after > before ? entered : after == 0 && before > 0 ? cleared : null;
            try {
                together(() -> this.moved(subject, stored, was, is.token()), about, alarm);
            } catch (RuntimeException unsaid) {
                // As it stands in the database: the next judgement moves and says it.
                if (stored == null) {
                    this.rows.remove(subject);
                } else {
                    stored.set(HostAlertLatchModel.JUDGED, was);
                }
                Blast.log("ALERT: could not say", subject, "of server", this.serverId, "yet -", unsaid);
            }
        }

        /**
         * Forgets one subject that is no longer there; the writer whose delete won sends {@code gone}, when there is
         * one to send.
         *
         * @param gone the alert of its going, null for a subject another alert speaks for (a pool's drive)
         * @return whether this writer's delete won
         */
        public boolean forget(@NonNull String subject, @NonNull String about, @Nullable Supplier<Alarm> gone) {
            Row stored = this.rows.remove(subject);
            if (stored == null) {
                return false;
            }
            try {
                return together(() -> Models.get(HostAlertLatchModel.class).find()
                    .where(HostAlertLatchModel.ID.eq(stored.get(HostAlertLatchModel.ID)))
                    .and(HostAlertLatchModel.JUDGED.eq(stored.get(HostAlertLatchModel.JUDGED))).delete() > 0,
                    about, gone);
            } catch (RuntimeException unsaid) {
                this.rows.put(subject, stored);
                Blast.log("ALERT: could not say", subject, "of server", this.serverId, "yet -", unsaid);
                return false;
            }
        }

        /**
         * Moves one subject's latch to a new name, keeping the state it holds and sending nothing: a device once named
         * where it was ({@code sda}) and now by what it is. Nothing moves when the new name is latched already.
         */
        public void rename(@NonNull String from, @NonNull String to) {
            Row stored = this.rows.get(from);
            if (stored == null || this.rows.containsKey(to)) {
                return;
            }
            int won = Models.get(HostAlertLatchModel.class).find()
                .where(HostAlertLatchModel.ID.eq(stored.get(HostAlertLatchModel.ID)))
                .and(HostAlertLatchModel.SUBJECT.eq(from)).assign(HostAlertLatchModel.SUBJECT, to).updateAll();
            this.rows.remove(from);
            if (won > 0) {
                stored.set(HostAlertLatchModel.SUBJECT, to);
                this.rows.put(to, stored);
            }
        }

        /** @return whether this writer's conditional write moved the subject from {@code was} to {@code is} */
        private boolean moved(@NonNull String subject, @Nullable Row stored, @Nullable String was,
                              @NonNull String is) {
            HostAlertLatchModel latches = Models.get(HostAlertLatchModel.class);
            if (stored == null) {
                Row row = latches.createEmptyRow();
                row.set(HostAlertLatchModel.SERVER_ID, this.serverId);
                row.set(HostAlertLatchModel.SUBJECT, subject);
                row.set(HostAlertLatchModel.JUDGED, is);
                if (latches.insertAllIfAbsent(List.of(row), HostAlertLatchModel.SERVER_ID, HostAlertLatchModel.SUBJECT)
                        .isEmpty()) {
                    return false;
                }
                this.rows.put(subject, row);
                return true;
            }
            int won = latches.find().where(HostAlertLatchModel.ID.eq(stored.get(HostAlertLatchModel.ID)))
                .and(HostAlertLatchModel.JUDGED.eq(was)).assign(HostAlertLatchModel.JUDGED, is).updateAll();
            if (won == 0) {
                return false;
            }
            stored.set(HostAlertLatchModel.JUDGED, is);
            return true;
        }
    }

    private HostAlerts() {
    }

    /** @return the server's latches as stored now */
    public static @NonNull Latches of(@NonNull Row server) {
        int serverId = server.get(HostModel.ID);
        Map<String, Row> rows = new HashMap<>();
        for (Row row : Models.get(HostAlertLatchModel.class).find().noCache()
                .where(HostAlertLatchModel.SERVER_ID.eq(serverId)).all()) {
            rows.put(row.get(HostAlertLatchModel.SUBJECT), row);
        }
        return new Latches(serverId, rows);
    }

    /** @return how serious a severity is, 0 for none: the order an alert compares in */
    static int rank(@Nullable AttentionSeverity severity) {
        return severity == null ? 0 : switch (severity) {
            case INFO -> 1;
            case WARNING -> 2;
            case ERROR -> 3;
        };
    }

    /**
     * Makes a move and queues its alert in one transaction.
     *
     * AIDEV-NOTE: a latch that moved while its alert met a busy database lost that alert for good, as the next
     * judgement found nothing to move (Kumulus, 2026-12-29 14:44): so both stand, or neither does and the next
     * judgement tries again.
     *
     * @return whether the move won
     */
    private static boolean together(@NonNull BooleanSupplier move, @NonNull String about,
                                    @Nullable Supplier<Alarm> alarm) {
        return Models.get(HostAlertLatchModel.class).getResolvedDatasource().inTransaction(() -> {
            boolean won = move.getAsBoolean();
            if (won && alarm != null) {
                Alarm said = alarm.get();
                Alerts.send(said.event(), about, said.subject(), said.body());
            }
            return won;
        });
    }
}
