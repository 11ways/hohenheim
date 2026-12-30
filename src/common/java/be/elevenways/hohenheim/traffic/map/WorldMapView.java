package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * What a world map of the traffic is opened with: what its live link asks for, the servers it draws a plate of, the map
 * and the names of its countries in the reader's language.
 *
 * AIDEV-NOTE: the map travels with the page that draws it, never in the bundle every page loads. Its cells are a country
 * per cell of a Mercator grid, run-length encoded; {@code servers} holds only servers whose frames the viewer's own link
 * carries, so a server somebody may not see is on no page of his.
 *
 * @param open     the live channel's open data (ActivityAsk)
 * @param servers  the servers of the deck, in its order
 * @param visitors whether the page shows visitors' addresses (the frames then carry them)
 * @param places   each country's point and name, in the order the cells number them from 1, the unknown one last
 * @param refused  the countries whose connections the kernel of this server refuses
 * @param before   what was stopped in the ten minutes before the page opened, oldest first; null when nothing counted it
 * @param cells    the grid's cells: pairs of bytes, a country's number (0 sea) and how many cells it runs on, in base64
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapView(@NonNull String open, @NonNull List<Server> servers, boolean visitors,
                           @NonNull List<Place> places, @NonNull List<String> refused,
                           @Nullable List<Before> before, @NonNull String cells) {

    public WorldMapView {
        Objects.requireNonNull(open, "open cannot be null");
        servers = List.copyOf(servers);
        places = List.copyOf(places);
        refused = List.copyOf(refused);
        before = before == null ? null : List.copyOf(before);
        Objects.requireNonNull(cells, "cells cannot be null");
        if (servers.isEmpty()) {
            throw new IllegalArgumentException("A world map draws at least one server");
        }
    }

    /**
     * A server of the deck.
     *
     * @param key          what its own calls name it by as their origin
     * @param country      the country it stands in; null when that is not known
     * @param lastMinute   its requests in the minute before the page opened, a rate until the picture heard a minute
     * @param kernelMinute packets its kernel drops a minute; null while nothing counts them
     * @param today        what was counted there today before the page opened
     */
    @HawkeyeClass
    public record Server(@NonNull String key, @NonNull String name, @Nullable String country, long lastMinute,
                         @Nullable Long kernelMinute, @NonNull Today today) {
    }

    /**
     * What a server counted today; null for what nothing counts, which is then neither drawn nor said.
     *
     * @param door   requests of banned addresses stopped at the door
     * @param kernel packets the kernel dropped
     */
    @HawkeyeClass
    public record Today(@Nullable Long requests, @Nullable Long attacks, @Nullable Long banned, @Nullable Long door,
                        @Nullable Long kernel) {
    }

    /** What came from a country and was stopped in one minute, which began at {@code second}. */
    @HawkeyeClass
    public record Before(long second, @NonNull String country, long attacks, long banned) {
    }

    /** A country: its code, where its lines start and its name in the reader's language. */
    @HawkeyeClass
    public record Place(@NonNull String code, float latitude, float longitude, @NonNull String name) {

        /** The code of the station a visitor of no known country stands at. */
        public static final String UNKNOWN = "??";
    }
}
