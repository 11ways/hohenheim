package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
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
 * @param told     what was stopped in those ten minutes, one by one, oldest first; empty where no address is shown
 * @param signedIn how many addresses somebody signed in from by country, a country none of them is in left out; null
 *                 when that is not known
 * @param refuse   the setting a country is refused with entirely; null for a reader who is not offered it
 * @param addresses the page of the addresses, at each of which a country may be refused; null with {@code refuse}
 * @param cells    the grid's cells: pairs of bytes, a country's number (0 sea) and how many cells it runs on, in base64
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapView(@NonNull String open, @NonNull List<Server> servers, boolean visitors,
                           @NonNull List<Place> places, @NonNull List<String> refused,
                           @Nullable List<Before> before, @NonNull List<Told> told,
                           @Nullable List<SignedIn> signedIn, @Nullable ListSetting refuse,
                           @Nullable String addresses, @NonNull String cells) {

    public WorldMapView {
        Objects.requireNonNull(open, "open cannot be null");
        servers = List.copyOf(servers);
        places = List.copyOf(places);
        refused = List.copyOf(refused);
        before = before == null ? null : List.copyOf(before);
        told = List.copyOf(told);
        signedIn = signedIn == null ? null : List.copyOf(signedIn);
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
     * @param kernelMinute packets its kernel drops a minute by rule; null while nothing counts them
     * @param today        what was counted there today before the page opened
     * @param report       its traffic report's address; null for a reader without one
     */
    @HawkeyeClass
    public record Server(@NonNull String key, @NonNull String name, @Nullable String country, long lastMinute,
                         @Nullable List<Packets> kernelMinute, @NonNull Today today, @Nullable String report) {

        public Server {
            kernelMinute = kernelMinute == null ? null : List.copyOf(kernelMinute);
        }
    }

    /** What a rule of a kernel dropped in a minute; {@code rule} is one of {@link #RULES}. */
    @HawkeyeClass
    public record Packets(@NonNull String rule, long count) {
    }

    /** The kernel's rules, in the order they are told: listed networks, refused countries, banned addresses. */
    public static final List<String> RULES = List.of("listed", "countries", "banned");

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

    /**
     * What came from a country and was stopped at a server in one minute, which began at {@code second}.
     *
     * @param server  the key of the server that stopped it
     * @param attacks the attacks refused, those at the door left out
     */
    @HawkeyeClass
    public record Before(@NonNull String server, long second, @NonNull String country, long attacks, long door,
                         long banned) {
    }

    /**
     * Something that was stopped before the page opened, at the server of the first plate.
     *
     * @param place  the {@link StoppedAt}'s key
     * @param method what the request asked with; for a ban its length in hours
     * @param asked  the path; for a ban its reason
     */
    @HawkeyeClass
    public record Told(@NonNull Instant at, @NonNull String place, @NonNull String country, @NonNull String visitor,
                       @NonNull String method, @NonNull String asked) {
    }

    /** From how many addresses of a country somebody signed in; null when only that nobody did is not known. */
    @HawkeyeClass
    public record SignedIn(@NonNull String country, @Nullable Long addresses) {
    }

    /** A setting that holds a list: where it is edited, and its path. */
    @HawkeyeClass
    public record ListSetting(@NonNull String address, @NonNull String path) {
    }

    /** A country: its code, where its lines start and its name in the reader's language. */
    @HawkeyeClass
    public record Place(@NonNull String code, float latitude, float longitude, @NonNull String name) {

        /** The code of the station a visitor of no known country stands at. */
        public static final String UNKNOWN = "??";
    }
}
