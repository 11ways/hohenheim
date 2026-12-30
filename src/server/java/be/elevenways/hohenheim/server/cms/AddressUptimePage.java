package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckUnasked;
import be.elevenways.hohenheim.server.outside.OutsideFigures;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.traffic.TrafficView;
import be.elevenways.hohenheim.traffic.UptimeView;
import be.elevenways.plumage.chart.MarkState;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficReader;
import be.elevenways.zenit.traffic.server.TrafficStore;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * An address's Uptime tab: the last hour per asking server, the answer time and the shares it answered, the months,
 * the answer-time graph with the Traffic screens' own period switch, and its closed outages of the last year.
 *
 * AIDEV-NOTE: every figure comes from the asks store's bucketed totals (OutsideFigures.uptime) and the graph from one
 * read of its span, never from loaded rows; the outages are the closed rows of site_outages, outside ones by the
 * address and the inside reading's by its site. An address's slow limit is its Address tab's (SiteDomainModel
 * .SLOW_MILLIS), else the default. Only an exact name is asked, so a pattern has no tab.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AddressUptimePage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("address_uptime"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.OUTSIDE_CHECK.of("uptime_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.UPTIME; }
    @Override public @NonNull Icon icon() { return Icon.of("heart-pulse"); }

    @Override
    public boolean visibleFor(@NonNull Row domain, @NonNull AccessContext access) {
        return OutsideCells.keyOf(domain) != null;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row domain) {
        Conduit conduit = request.conduit();
        TrafficScreens.declareOn(conduit);
        AccessContext viewer = AccessContext.of(conduit);
        TrafficScreens.Asked asked = TrafficScreens.Asked.of(conduit);
        String key = Objects.requireNonNull(OutsideCells.keyOf(domain), "visibleFor admits an asked address");
        String address = domain.get(SiteDomainModel.HOSTNAME)
            + Objects.requireNonNullElse(domain.get(SiteDomainModel.PATH), "");
        Instant now = Now.instant();
        ZoneId zone = OfficeZone.office();
        Duration slow = slowOf(domain);
        List<String> askers = CheckRounds.askerNames();
        OutsideFigures.Uptime uptime = OutsideFigures.uptime(key, slow, askers, now, zone);
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS);
        Microcopy measured = SiteOutages.askersOf(askers);
        TrafficView graph = store == null ? null : TrafficScreens.timesView(store.reader().collected(
                TrafficQuery.ending(Set.of(key), asked.window(), asked.until() == null ? now : asked.until(), zone),
                false), asked,
            CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.DOMAINS, domain.get(SiteDomainModel.ID),
                HohenheimSlugs.Tab.UPTIME), HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_time_title"),
            step -> HohenheimMicrocopy.OUTSIDE_CHECK.of("answer_time_lead").withArg("step", step)
                .withArg("askers", measured),
            AddressUptimePage::seriesWords, viewer);
        Row site = Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID));
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", HohenheimMicrocopy.OUTSIDE_CHECK.of("uptime_page_title").withArg("name", address)
            .asString(conduit));
        vars.put("head", recordHead(conduit));
        // A target no server may ask says so in place of who asks it: no mark and no outage would say nothing.
        CheckUnasked unasked = CheckRounds.unasked(key);
        vars.put("view", new UptimeView(uptime.warning() != null ? uptime.warning()
            : unasked != null ? unasked.shortWords() : asked(askers, uptime.first()),
            askerRows(uptime, ServerSight.askersTold(viewer), conduit),
            HohenheimMicrocopy.OUTSIDE_CHECK.of("at_time").withArg("at", uptime.from()),
            HohenheimMicrocopy.OUTSIDE_CHECK.of("at_time").withArg("at",
                uptime.from().plus(Duration.ofMinutes(OutsideFigures.ASKER_MARKS - 1))),
            figures(uptime), OfficeZone.reader(viewer).facts().shortMonths(), years(uptime), graph,
            outages(address, site, viewer)));
        return new RenderTemplateResult(HohenheimTemplateIds.RECORD_UPTIME, vars);
    }

    /** @return an own address's slow limit: its Address tab's, else the default */
    static @NonNull Duration slowOf(@NonNull Row domain) {
        return OutsideFigures.slowLimit(domain.get(SiteDomainModel.SLOW_MILLIS));
    }

    /** @return the graph's words for a series of the answer time, as the board names them; null for another */
    private static @Nullable Microcopy seriesWords(@NonNull String key) {
        return TrafficReader.MEDIAN_SERIES.equals(key) ? HohenheimMicrocopy.OUTSIDE_CHECK.of("series_usual")
            : TrafficReader.SLOWEST_SERIES.equals(key) ? HohenheimMicrocopy.OUTSIDE_CHECK.of("series_slowest")
            : null;
    }

    /** @return who asks it from outside every minute, and since when */
    private static @NonNull Microcopy asked(@NonNull List<String> askers, @Nullable LocalDate first) {
        Microcopy who = SiteOutages.askersOf(askers);
        return first == null
            ? HohenheimMicrocopy.OUTSIDE_CHECK.of("uptime_asked_never").withArg("count", askers.size())
                .withArg("askers", who)
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("uptime_asked").withArg("count", askers.size())
                .withArg("askers", who).withArg("since", first);
    }

    /** @return a row of marks per asking server, each with its reading */
    private static @NonNull List<UptimeView.Asker> askerRows(OutsideFigures.@NonNull Uptime uptime,
                                                             @NonNull UnaryOperator<Microcopy> told,
                                                             @NonNull Conduit conduit) {
        List<UptimeView.Asker> rows = new ArrayList<>();
        for (Map.Entry<String, List<MarkState>> asker : uptime.askers().entrySet()) {
            String name = told.apply(Microcopy.literal(asker.getKey())).asString(conduit);
            List<MarkState> marks = asker.getValue();
            int counted = 0;
            int failed = 0;
            int slow = 0;
            Instant last = null;
            for (int i = 0; i < marks.size(); i++) {
                MarkState mark = marks.get(i);
                if (mark != MarkState.NONE) {
                    counted++;
                    last = uptime.from().plus(Duration.ofMinutes(i));
                }
                failed += mark == MarkState.FAILED ? 1 : 0;
                slow += mark == MarkState.SLOW ? 1 : 0;
            }
            rows.add(new UptimeView.Asker(name, marks, HohenheimMicrocopy.OUTSIDE_CHECK.of("asker_reading")
                .withArg("asker", name).withArg("reading", OutsideCells.askerReading(counted, failed, slow,
                    last)).asString(conduit)));
        }
        return rows;
    }

    /** @return the figures: the answer time now, the three shares and the share slower than its limit */
    private static @NonNull List<TrafficView.Figure> figures(OutsideFigures.@NonNull Uptime uptime) {
        List<TrafficView.Figure> figures = new ArrayList<>();
        figures.add(figure("answer", HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_answers_in"),
            uptime.answerMillis() == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_none")
                : OutsideCells.answerTime(uptime.answerMillis())));
        figures.add(figure("day", HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_day"), share(uptime.day())));
        figures.add(figure("month", HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_month"), share(uptime.month())));
        if (uptime.first() != null) {
            figures.add(figure("since", HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_since")
                .withArg("since", uptime.first()), share(uptime.since())));
        }
        figures.add(figure("slower", HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_slower")
            .withArg("limit", uptime.slow()), share(uptime.slower())));
        return figures;
    }

    private static TrafficView.@NonNull Figure figure(@NonNull String key, @NonNull Microcopy label,
                                                      @NonNull Microcopy value) {
        return new TrafficView.Figure(key, label, value, null, false, null);
    }

    /** @return a share in the reader's words, "Not counted" for none */
    private static @NonNull Microcopy share(@Nullable Percent share) {
        return share == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("figure_none")
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("share_value").withArg("share", share);
    }

    /** @return the months table, a whole 100% drawn quiet */
    private static @NonNull List<UptimeView.Year> years(OutsideFigures.@NonNull Uptime uptime) {
        List<UptimeView.Year> years = new ArrayList<>();
        for (OutsideFigures.Year year : uptime.years()) {
            List<UptimeView.Share> months = new ArrayList<>(12);
            for (Percent month : year.months()) {
                months.add(cell(month));
            }
            years.add(new UptimeView.Year(year.year(), months, cell(year.whole())));
        }
        return years;
    }

    private static UptimeView.@NonNull Share cell(@Nullable Percent share) {
        return share == null ? new UptimeView.Share(null, false)
            : new UptimeView.Share(share(share), share.compareTo(Percent.of(100)) == 0);
    }

    /**
     * @return the closed outages of the address, asked from outside, and of its site's inside reading, the newest
     *         first; closed rows are kept a year (CleanOldOutages)
     */
    private static @NonNull List<UptimeView.Outage> outages(@NonNull String address, @Nullable Row site,
                                                           @NonNull AccessContext viewer) {
        List<Row> closed = new ArrayList<>(Models.get(SiteOutageModel.class).find().noCache()
            .where(SiteOutageModel.ADDRESS.eq(address)).where(SiteOutageModel.ENDED_AT.isNotNull()).all());
        if (site != null) {
            closed.addAll(Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.SITE_ID.eq(site.get(SiteModel.ID))).where(SiteOutageModel.ADDRESS.isNull())
                .where(SiteOutageModel.ENDED_AT.isNotNull()).all());
        }
        closed.sort(Comparator.comparing((Row row) -> downSince(row),
            Comparator.nullsLast(Comparator.reverseOrder())));
        ZoneId zone = OfficeZone.office();
        String server = LinkedServers.ownName();
        String app = site == null ? address : DomainParts.appName(site, viewer);
        List<UptimeView.Outage> outages = new ArrayList<>();
        for (Row outage : closed) {
            Instant from = outage.get(SiteOutageModel.DOWN_SINCE);
            Instant until = outage.get(SiteOutageModel.ENDED_AT);
            if (from == null || until == null) {
                continue;
            }
            boolean sameDay = LocalDate.ofInstant(from, zone).equals(LocalDate.ofInstant(until, zone));
            outages.add(new UptimeView.Outage(HohenheimMicrocopy.OUTSIDE_CHECK.of("at_datetime").withArg("at", from),
                HohenheimMicrocopy.OUTSIDE_CHECK.of(sameDay ? "at_time" : "at_datetime").withArg("at", until),
                HohenheimMicrocopy.OUTSIDE_CHECK.of("outage_lasted").withArg("duration", Duration.between(from, until)),
                what(outage, app, server)));
        }
        return outages;
    }

    /**
     * @return what happened in words: the inside reading's, or the reason the asks from outside got no answer (an
     *         address's or a watched thing's)
     */
    static @NonNull Microcopy what(@NonNull Row outage, @NonNull String app, @NonNull String server) {
        CheckFailure reason = CheckFailure.forToken(outage.get(SiteOutageModel.REASON));
        if (outage.get(SiteOutageModel.ADDRESS) == null && outage.get(SiteOutageModel.WATCHED_THING_ID) == null) {
            return HohenheimMicrocopy.OUTSIDE_CHECK.of("outage_inside").withArg("name", app);
        }
        Microcopy why = reason == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_unknown")
            : reason.reason(outage.get(SiteOutageModel.DETAIL), server);
        CheckFamily family = CheckFamily.forToken(outage.get(SiteOutageModel.FAMILY));
        return family == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("outage_outside").withArg("reason", why)
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("outage_family").withArg("family", family.label())
                .withArg("reason", why);
    }

    private static @Nullable Instant downSince(@NonNull Row outage) {
        return outage.get(SiteOutageModel.DOWN_SINCE);
    }
}
