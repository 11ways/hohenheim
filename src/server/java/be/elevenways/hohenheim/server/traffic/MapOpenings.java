package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.KnownPeople;
import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.PlateState;
import be.elevenways.hohenheim.traffic.map.StoppedAt;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What this server's plate of a world map starts from, as its own totals know it: read for its own page, and for its
 * master's, which asks over the link ({@link ToldTraffic}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MapOpenings {

    /** How much of what was stopped before a page opened travels with it, one by one. */
    private static final int MOST_TOLD = 300;

    private MapOpenings() {
    }

    /** @return the key of this server's own plate */
    public static @NonNull String key() {
        return String.valueOf(HostModel.localHostId());
    }

    /**
     * @param shows    what the picture shows: every site, or one, whose picture hears that site alone; what this
     *                 server stopped is of every site and of none
     * @param visitors whether it shows visitors' addresses, with its sheets
     * @param report   the address of its traffic report
     */
    public static WorldMapView.@NonNull Opening here(@NonNull String key, @NonNull String name,
                                                     @NonNull ActivityAsk shows, boolean visitors,
                                                     @Nullable String report) {
        boolean every = shows.kind() == ActivityAsk.Kind.EVERY;
        boolean sheets = every && visitors;
        List<WorldMapView.Told> told = sheets ? StoppedVisitors.lately() : List.of();
        return new WorldMapView.Opening(server(key, name, shows, sheets ? report : null),
            every ? List.copyOf(CountryGate.INSTANCE.refusedNow()) : List.of(), every ? before() : null,
            told.subList(Math.max(0, told.size() - MOST_TOLD), told.size()), sheets ? signedIn() : null);
    }

    private static @Nullable List<WorldMapView.SignedIn> signedIn() {
        Map<String, Long> counted = KnownPeople.INSTANCE.addressesByCountry();
        return counted == null ? null : counted.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(each -> new WorldMapView.SignedIn(each.getKey(), each.getValue())).toList();
    }

    /** @return what was stopped in each of the last ten minutes by country; null when nothing counts it */
    private static @Nullable List<WorldMapView.Before> before() {
        List<WorldMapView.Before> minutes = new ArrayList<>();
        Instant now = Now.instant().truncatedTo(ChronoUnit.MINUTES);
        for (int ago = 9; ago >= 0; ago--) {
            Instant from = now.minus(ago, ChronoUnit.MINUTES);
            StoppedVisitors.Stopped stopped = StoppedVisitors.between(from, from.plus(1, ChronoUnit.MINUTES),
                TrafficGranularity.MINUTE);
            if (stopped == null) {
                return null;
            }
            Map<String, Long> attacks = new HashMap<>();
            for (StoppedAt place : List.of(StoppedAt.SITE, StoppedAt.SSH)) {
                stopped.byCountry().getOrDefault(place, Map.of())
                    .forEach((country, count) -> attacks.merge(country, count, Long::sum));
            }
            Map<String, Long> door = stopped.byCountry().getOrDefault(StoppedAt.DOOR, Map.of());
            Map<String, Long> banned = stopped.byCountry().getOrDefault(StoppedAt.BAN, Map.of());
            for (Map<String, Long> beside : List.of(door, banned)) {
                beside.keySet().forEach(country -> attacks.putIfAbsent(country, 0L));
            }
            attacks.forEach((country, count) -> minutes.add(new WorldMapView.Before(from.getEpochSecond(),
                country, count, door.getOrDefault(country, 0L), banned.getOrDefault(country, 0L))));
        }
        return minutes;
    }

    /** @return this server's plate: its requests today and in the last whole minute, as the totals counted them */
    private static WorldMapView.@NonNull Server server(@NonNull String key, @NonNull String name,
                                                       @NonNull ActivityAsk shows, @Nullable String report) {
        Set<String> sources = shows.kind() == ActivityAsk.Kind.EVERY ? Set.of()
            : Set.of(Objects.requireNonNull(shows.value(), "one site's ask names it"));
        Instant now = Now.instant();
        ZoneId office = OfficeZone.office();
        Instant midnight = now.atZone(office).toLocalDate().atStartOfDay(office).toInstant();
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.WEB);
        Long today = store == null ? null : Long.valueOf(store.reader().totals(
            new TrafficQuery(sources, midnight, now.plusSeconds(1), TrafficGranularity.HOUR)).requests());
        Long before = store == null ? null : Long.valueOf(store.reader().totals(
            new TrafficQuery(sources, minute.minus(1, ChronoUnit.MINUTES), minute, TrafficGranularity.MINUTE))
            .requests());
        Row host = HostModel.localHostRow();
        boolean every = shows.kind() == ActivityAsk.Kind.EVERY;
        StoppedVisitors.Stopped stopped = every
            ? StoppedVisitors.between(midnight, now.plusSeconds(1), TrafficGranularity.HOUR) : null;
        StoppedVisitors.Stopped lately = every ? StoppedVisitors.between(minute.minus(1, ChronoUnit.MINUTES), minute,
            TrafficGranularity.MINUTE) : null;
        return new WorldMapView.Server(key, name,
            host == null ? null : VisitorCountries.INSTANCE.of(host.get(HostModel.PUBLIC_IPV4)),
            PlateState.LIVE.storageKey(), before,
            lately == null || lately.packets().isEmpty() ? null : WorldMapView.RULES.stream()
                .filter(lately.packets()::containsKey)
                .map(rule -> new WorldMapView.Packets(rule, lately.packets().get(rule))).toList(),
            stopped == null ? new WorldMapView.Today(today, null, null, null, null)
                : new WorldMapView.Today(today, stopped.at(StoppedAt.SITE) + stopped.at(StoppedAt.SSH),
                    stopped.at(StoppedAt.BAN), stopped.at(StoppedAt.DOOR), stopped.allPackets()),
            report);
    }
}
