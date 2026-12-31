package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.TrafficAsks;
import be.elevenways.hohenheim.server.traffic.MapOpenings;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Regions;
import be.elevenways.zenit.server.setting.SettingLocations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What the world map of the traffic is opened with: the servers' plates ({@link MapOpenings}) and the map.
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
     * @param viewer   whose sight decides which linked servers stand on it: the reader, or whoever made a TV link;
     *                 null for nobody, who is shown none
     */
    static @NonNull WorldMapView view(@NonNull Conduit conduit, @NonNull ActivityAsk shows, @NonNull String open,
                                      boolean visitors, @Nullable AccessContext viewer) {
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
        return new WorldMapView(open, every && viewer != null, openings(shows, visitors, viewer), visitors, places,
            refuse == null ? null : new WorldMapView.ListSetting(refuse.toUrl(),
                HohenheimSettings.Security.REFUSED_COUNTRIES.getPath()),
            refuse == null ? null : CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES).toUrl(), CELLS);
    }

    /**
     * @return the plates a map starts from: this server's own with all it counted, then every linked server the viewer
     *         is shown, each waiting to be heard
     */
    private static @NonNull List<WorldMapView.Opening> openings(@NonNull ActivityAsk shows, boolean visitors,
                                                                @Nullable AccessContext viewer) {
        List<WorldMapView.Opening> openings = new ArrayList<>();
        openings.add(MapOpenings.here(MapOpenings.key(), LinkedServers.ownName(), shows, visitors,
            CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC).toUrl()));
        if (shows.kind() == ActivityAsk.Kind.EVERY) {
            openings.addAll(TrafficAsks.unheard(viewer));
        }
        return openings;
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
