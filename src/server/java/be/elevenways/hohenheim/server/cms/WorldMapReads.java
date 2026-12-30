package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.brand.Brands;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.ui.Regions;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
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
        return new WorldMapView(open, List.of(server(conduit, shows)), visitors, places, CELLS);
    }

    /** @return this server's plate: its requests today and in the last whole minute, as the totals counted them */
    private static WorldMapView.@NonNull Server server(@NonNull Conduit conduit, @NonNull ActivityAsk shows) {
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
        VisitorFacts.Facts known = host == null ? null : VisitorFacts.INSTANCE.of(host.get(HostModel.PUBLIC_IPV4));
        return new WorldMapView.Server(String.valueOf(HostModel.localHostId()), Brands.nameOrDefault(conduit),
            known == null ? null : known.country(), before, null,
            new WorldMapView.Today(today, null, null, null, null));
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
