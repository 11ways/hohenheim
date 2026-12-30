package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.KnownPeople;
import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.StoppedAt;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.brand.Brands;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Regions;
import be.elevenways.zenit.server.setting.SettingLocations;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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
 * What the world map of the traffic is opened with: this server's plate with what its totals know of it, and the map.
 *
 * AIDEV-NOTE: the map (resources world-map/) is made from Natural Earth, public domain: its 1:50m land and tiny
 * countries, its 1:110m countries. cells.txt is a country per cell of a flat Mercator grid ({@code WorldGrid} says of
 * which size and bounds) as run-length pairs in base64, the countries numbered from 1 in the order of places.csv
 * (code, latitude and longitude of the point its lines start at); 255 is land of no country. The names are the
 * shipped catalogs' ({@code Regions}), in the reader's language, never a table here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class WorldMapReads {

    /** A country and the point its lines start at. */
    private record Point(@NonNull String code, float latitude, float longitude) {
    }

    /** Where a visitor of no known country stands: the South Pacific, far from every coast. */
    private static final float UNKNOWN_LATITUDE = -38f;
    private static final float UNKNOWN_LONGITUDE = -128f;

    private static final String CELLS = resource("/world-map/cells.txt").strip();
    private static final List<Point> POINTS = points();

    /** How much of what was stopped before a page opened travels with it, one by one. */
    private static final int MOST_TOLD = 300;

    private WorldMapReads() {
    }

    /**
     * @param shows    what the picture shows: every site, or one
     * @param open     what its link asks for, spelled: {@code shows}, or a TV link
     * @param visitors whether it shows visitors' addresses
     */
    static @NonNull WorldMapView view(@NonNull Conduit conduit, @NonNull ActivityAsk shows, @NonNull String open,
                                      boolean visitors) {
        AccessContext reader = AccessContext.of(conduit);
        List<WorldMapView.Place> places = new ArrayList<>(POINTS.size() + 1);
        for (Point point : POINTS) {
            places.add(new WorldMapView.Place(point.code(), point.latitude(), point.longitude(),
                reader.text(Regions.name(point.code()))));
        }
        places.add(new WorldMapView.Place(WorldMapView.Place.UNKNOWN, UNKNOWN_LATITUDE, UNKNOWN_LONGITUDE,
            reader.text(HohenheimMicrocopy.TRAFFIC_SCREEN.of("map_unknown_country"))));
        boolean every = shows.kind() == ActivityAsk.Kind.EVERY;
        // One site's picture hears that site alone; what this server stopped is of every site and of none.
        boolean sheets = every && visitors;
        BoundEndpoint<?> refuse = sheets
            ? SettingLocations.SEAM.require().editedAt(HohenheimSettings.Security.REFUSED_COUNTRIES, reader) : null;
        List<WorldMapView.Told> told = sheets ? StoppedVisitors.lately() : List.of();
        return new WorldMapView(open, List.of(server(conduit, shows, visitors)), visitors, places,
            every ? List.copyOf(CountryGate.INSTANCE.refusedNow()) : List.of(), every ? before() : null,
            told.subList(Math.max(0, told.size() - MOST_TOLD), told.size()), sheets ? signedIn() : null,
            refuse == null ? null : new WorldMapView.ListSetting(refuse.toUrl(),
                HohenheimSettings.Security.REFUSED_COUNTRIES.getPath()),
            refuse == null ? null : CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES).toUrl(), CELLS);
    }

    private static @Nullable List<WorldMapView.SignedIn> signedIn() {
        Map<String, Long> counted = KnownPeople.INSTANCE.addressesByCountry();
        return counted == null ? null : counted.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(each -> new WorldMapView.SignedIn(each.getKey(), each.getValue())).toList();
    }

    /** @return what was stopped in each of the last ten minutes by country; null when nothing counts it */
    private static @Nullable List<WorldMapView.Before> before() {
        List<WorldMapView.Before> minutes = new ArrayList<>();
        String here = String.valueOf(HostModel.localHostId());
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
            attacks.forEach((country, count) -> minutes.add(new WorldMapView.Before(here, from.getEpochSecond(),
                country, count, door.getOrDefault(country, 0L), banned.getOrDefault(country, 0L))));
        }
        return minutes;
    }

    /** @return this server's plate: its requests today and in the last whole minute, as the totals counted them */
    private static WorldMapView.@NonNull Server server(@NonNull Conduit conduit, @NonNull ActivityAsk shows,
                                                       boolean visitors) {
        Set<String> sources = shows.kind() == ActivityAsk.Kind.EVERY ? Set.of()
            : Set.of(Objects.requireNonNull(shows.value(), "one site's ask names it"));
        Instant now = Now.instant();
        ZoneId office = OfficeZone.office();
        Instant midnight = now.atZone(office).toLocalDate().atStartOfDay(office).toInstant();
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.WEB);
        Long today = store == null ? null : Long.valueOf(store.reader().totals(
            new TrafficQuery(sources, midnight, now.plusSeconds(1), TrafficGranularity.HOUR)).requests());
        long before = store == null ? 0 : store.reader().totals(
            new TrafficQuery(sources, minute.minus(1, ChronoUnit.MINUTES), minute, TrafficGranularity.MINUTE))
            .requests();
        Row host = HostModel.localHostRow();
        boolean every = shows.kind() == ActivityAsk.Kind.EVERY;
        StoppedVisitors.Stopped stopped = every
            ? StoppedVisitors.between(midnight, now.plusSeconds(1), TrafficGranularity.HOUR) : null;
        StoppedVisitors.Stopped lately = every ? StoppedVisitors.between(minute.minus(1, ChronoUnit.MINUTES), minute,
            TrafficGranularity.MINUTE) : null;
        return new WorldMapView.Server(String.valueOf(HostModel.localHostId()), Brands.nameOrDefault(conduit),
            host == null ? null : VisitorCountries.INSTANCE.of(host.get(HostModel.PUBLIC_IPV4)), before,
            lately == null || lately.packets().isEmpty() ? null : WorldMapView.RULES.stream()
                .filter(lately.packets()::containsKey)
                .map(rule -> new WorldMapView.Packets(rule, lately.packets().get(rule))).toList(),
            stopped == null ? new WorldMapView.Today(today, null, null, null, null)
                : new WorldMapView.Today(today, stopped.at(StoppedAt.SITE) + stopped.at(StoppedAt.SSH),
                    stopped.at(StoppedAt.BAN), stopped.at(StoppedAt.DOOR), stopped.allPackets()),
            every && visitors ? CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC).toUrl() : null);
    }

    private static @NonNull List<Point> points() {
        List<Point> points = new ArrayList<>();
        for (String line : resource("/world-map/places.csv").strip().split("\n")) {
            String[] parts = line.split(",");
            points.add(new Point(parts[0], Float.parseFloat(parts[1]), Float.parseFloat(parts[2])));
        }
        return List.copyOf(points);
    }

    private static @NonNull String resource(@NonNull String name) {
        try (InputStream in = WorldMapReads.class.getResourceAsStream(name)) {
            return new String(Objects.requireNonNull(in, name + " is in the jar").readAllBytes(),
                StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
