package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.OutsideCell;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckAsker;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.outside.CheckUnasked;
import be.elevenways.hohenheim.server.outside.OutsideFigures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * What the Addresses list says of the checks from outside: three columns (the recent marks, the answer time or what
 * is wrong since when, the share of 30 days) and the sentence above the rows saying who asks.
 *
 * AIDEV-NOTE: a page of rows costs the asks store's two reads and one read of the open outages, whatever the number
 * of rows (OutsideFigures.rows). What is wrong is the open outage row's, kept from its first failing round, so a row
 * says it before it is told; a healthy row says only its answer time and share, no colour but its marks. A pattern
 * is never asked and has empty cells.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class OutsideCells {

    /** The recent marks. */
    static final String RECENT_COLUMN = "outside_recent";

    /** The answer time now, or what is wrong since when. */
    static final String ANSWER_COLUMN = "outside_answer";

    /** How much of the last 30 days it answered. */
    static final String SHARE_COLUMN = "outside_share";

    /** The three columns, in the order the list draws them. */
    static final List<String> COLUMNS = List.of(RECENT_COLUMN, ANSWER_COLUMN, SHARE_COLUMN);

    /** One address's three cells; a pattern's are all null. */
    record Cells(@Nullable OutsideCell recent, @Nullable OutsideCell answer, @Nullable OutsideCell share) {

        static final Cells NONE = new Cells(null, null, null);

        /** @return the cell of a column, null for a column that is none of the three */
        @Nullable OutsideCell of(@NonNull String column) {
            return switch (column) {
                case RECENT_COLUMN -> this.recent;
                case ANSWER_COLUMN -> this.answer;
                case SHARE_COLUMN -> this.share;
                default -> null;
            };
        }
    }

    private OutsideCells() {
    }

    /** @return the key an address or a watched thing is asked by, null for a pattern no round asks */
    static @Nullable String keyOf(@NonNull Row row) {
        if (row.getModel() instanceof WatchedThingModel) {
            UUID thing = row.get(WatchedThingModel.ID);
            return thing == null ? null : CheckTarget.thingKey(thing);
        }
        String host = row.get(SiteDomainModel.HOSTNAME);
        if (host == null || host.isBlank() || !AppHealth.exact(row)) {
            return null;
        }
        return CheckTarget.addressKey(host + Objects.requireNonNullElse(row.get(SiteDomainModel.PATH), ""));
    }

    /** @return the answer time above which a row's answer is slow: its own limit, else the default */
    static @NonNull Duration slowOf(@NonNull Row row) {
        return row.getModel() instanceof WatchedThingModel
            ? OutsideFigures.slowLimit(row.get(WatchedThingModel.SLOW_MILLIS)) : AddressUptimePage.slowOf(row);
    }

    /** @return the cells of a page of addresses or watched things, read once for all of them */
    static @NonNull Function<Row, Cells> of(@NonNull List<Row> domains, @NonNull AccessContext access) {
        List<String> keys = new ArrayList<>();
        Map<String, Duration> slow = new HashMap<>();
        for (Row domain : domains) {
            String key = keyOf(domain);
            if (key != null) {
                keys.add(key);
                slow.put(key, slowOf(domain));
            }
        }
        if (keys.isEmpty()) {
            return domain -> Cells.NONE;
        }
        Map<String, OutsideFigures.Row> rows = OutsideFigures.rows(keys,
            key -> slow.getOrDefault(key, OutsideFigures.DEFAULT_SLOW), Now.instant());
        Map<String, Row> open = new HashMap<>();
        for (Row outage : Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.OPEN_KEY.in(keys)).all()) {
            open.put(outage.get(SiteOutageModel.OPEN_KEY), outage);
        }
        Map<String, Cells> cells = new LinkedHashMap<>();
        for (String key : keys) {
            OutsideFigures.Row row = rows.get(key);
            cells.put(key, row == null ? Cells.NONE : cells(key, row, open.get(key), access));
        }
        return domain -> {
            String key = keyOf(domain);
            return key == null ? Cells.NONE : cells.getOrDefault(key, Cells.NONE);
        };
    }

    /** @return one address's cells from its figures and its open outage row */
    private static @NonNull Cells cells(@NonNull String key, OutsideFigures.@NonNull Row row, @Nullable Row outage,
                                        @NonNull AccessContext access) {
        OutsideCell recent = row.marksWarning() != null ? OutsideCell.words(row.marksWarning(), true)
            : OutsideCell.marks(row.marks(), reading(row.counted(), row.failed(), row.slow(),
            row.last()).resolve(OfficeZone.reader(access), access.messageResolver()));
        OutsideCell answer = answer(key, row, outage);
        OutsideCell share = row.shareWarning() != null ? OutsideCell.words(row.shareWarning(), true)
            : row.share() == null ? null
            : OutsideCell.words(HohenheimMicrocopy.OUTSIDE_CHECK.of("share_value").withArg("share", row.share()),
                false);
        return new Cells(recent, answer, share);
    }

    /** @return what a row of marks says to a reader who cannot see it */
    static @NonNull Microcopy reading(int counted, int failed, int slow, @Nullable Instant last) {
        return reading("marks_reading", "marks_reading_none", counted, failed, slow, last);
    }

    /**
     * @return what one asking server's row of marks says, its span (the last hour) named by the sentence around it:
     *         an asker asks in turns, so its count is its turns
     */
    static @NonNull Microcopy askerReading(int counted, int failed, int slow, @Nullable Instant last) {
        return reading("asker_marks_reading", "asker_marks_reading_none", counted, failed, slow, last);
    }

    private static @NonNull Microcopy reading(@NonNull String some, @NonNull String none, int counted, int failed,
                                              int slow, @Nullable Instant last) {
        return last == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of(none)
            : HohenheimMicrocopy.OUTSIDE_CHECK.of(some).withArg("count", counted)
                .withArg("failed", failed).withArg("slow", slow).withArg("last", last);
    }

    /**
     * @return what is wrong since when while an outage is open, else why it cannot be asked at all, else the answer
     *         time now; null when none of them
     */
    private static @Nullable OutsideCell answer(@NonNull String key, OutsideFigures.@NonNull Row row,
                                                @Nullable Row outage) {
        Instant since = outage == null ? null : outage.get(SiteOutageModel.DOWN_SINCE);
        if (since != null) {
            CheckFamily family = CheckFamily.forToken(outage.get(SiteOutageModel.FAMILY));
            if (family != null) {
                return OutsideCell.words(HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_family_since")
                    .withArg("family", family.label()).withArg("since", since), true);
            }
            CheckFailure reason = CheckFailure.forToken(outage.get(SiteOutageModel.REASON));
            Microcopy words = reason == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("short_no_answer")
                : reason.shortWords(outage.get(SiteOutageModel.DETAIL));
            return OutsideCell.words(HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_since").withArg("words", words)
                .withArg("since", since), true);
        }
        CheckUnasked unasked = CheckRounds.unasked(key);
        if (unasked != null) {
            return OutsideCell.words(unasked.shortWords(), unasked.wrong());
        }
        // A thing that reports in answers in no time (its asks are counted at 0 ms): its row says when it last
        // reported instead, as the board's "Reported 02:04".
        Instant reported = outage == null ? null : outage.get(SiteOutageModel.REPORTED_AT);
        if (reported != null) {
            return OutsideCell.words(HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_reported").withArg("at", reported),
                false);
        }
        Double millis = row.answerMillis();
        return millis == null ? null : OutsideCell.words(answerTime(millis), false);
    }

    /** @return an answer time in the reader's words ("84 ms") */
    static @NonNull Microcopy answerTime(double millis) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_time")
            .withArg("time", Duration.ofNanos(Math.round(millis * 1_000_000)));
    }

    /**
     * The sentence above the rows: who asks them from outside every minute, or that a server linked to no other, or
     * whose master may only look, asks them itself; and, where this server has no IPv6, that nothing is asked over it.
     */
    static @NonNull Microcopy lead() {
        List<String> askers = CheckRounds.askerNames();
        Row master = MasterReach.onlyLooks() ? LinkedServers.master() : null;
        Microcopy lead = master != null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("list_lead_only_looked_at")
                .withArg("master", String.valueOf((Object) master.get(LinkedServerModel.NAME)))
            : askers.size() < 2 ? HohenheimMicrocopy.OUTSIDE_CHECK.of("list_lead_single")
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("list_lead").withArg("count", askers.size())
                .withArg("askers", SiteOutages.askersOf(askers));
        return CheckAsker.ownFamilies().contains(CheckFamily.IPV6) ? lead
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("list_lead_no_ipv6").withArg("lead", lead);
    }
}
