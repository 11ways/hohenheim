package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a world map of the traffic is opened with: what its live link asks for, the servers it draws a plate of, the map
 * and the names of its countries in the reader's language.
 *
 * AIDEV-NOTE: the map travels with the page that draws it, never in the bundle every page loads. Its cells are a country
 * per cell of a Mercator grid, run-length encoded; {@code openings} holds only servers this viewer is shown, so a server
 * somebody may not see is on no page of his. A linked server's opening arrives over its own channel after the page did
 * ({@link LinkedTraffic}), so no page waits for another server.
 *
 * @param open     the live channel's open data (ActivityAsk)
 * @param linked   whether the page also listens to linked servers, of which there may be none yet
 * @param openings the servers of the deck and what each counted before, in its order, this installation first
 * @param visitors whether the page shows visitors' addresses (the frames then carry them)
 * @param places   each country's point and name, in the order the cells number them from 1, the unknown one last
 * @param refuse   the setting a country is refused with entirely at this installation; null for a reader who is not
 *                 offered it
 * @param addresses the page of the addresses, at each of which a country may be refused; null with {@code refuse}
 * @param cells    the grid's cells: pairs of bytes, a country's number (0 sea) and how many cells it runs on, in base64
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapView(@NonNull String open, boolean linked, @NonNull List<Opening> openings, boolean visitors,
                           @NonNull List<Place> places, @Nullable ListSetting refuse,
                           @Nullable String addresses, @NonNull String cells) {

    public WorldMapView {
        Objects.requireNonNull(open, "open cannot be null");
        openings = List.copyOf(openings);
        places = List.copyOf(places);
        Objects.requireNonNull(cells, "cells cannot be null");
        if (openings.isEmpty()) {
            throw new IllegalArgumentException("A world map draws at least one server");
        }
    }

    /** @return the order the servers stand in wherever the page names them: west to east, those of no known place last */
    @NonNull Comparator<Server> westToEast() {
        Map<String, Float> longitudes = new HashMap<>();
        this.places.forEach(place -> longitudes.put(place.code(), place.longitude()));
        return Comparator.comparingDouble((Server server) -> server.country() == null ? 999f
            : longitudes.getOrDefault(server.country(), 999f)).thenComparing(Server::name);
    }

    /**
     * What a server's plate and sheets start from.
     *
     * @param refused  the countries whose connections its kernel refuses
     * @param before   what was stopped there in the ten minutes before, oldest first; null when nothing counted it
     * @param told     what was stopped in those ten minutes, one by one, oldest first; empty where no address is shown
     * @param signedIn how many addresses somebody signed in from there by country, a country none of them is in left
     *                 out; null when that is not known
     */
    @HawkeyeClass
    public record Opening(@NonNull Server server, @NonNull List<String> refused, @Nullable List<Before> before,
                          @NonNull List<Told> told, @Nullable List<SignedIn> signedIn) {

        public Opening {
            refused = List.copyOf(refused);
            before = before == null ? null : List.copyOf(before);
            told = List.copyOf(told);
            signedIn = signedIn == null ? null : List.copyOf(signedIn);
        }

        /** @return the opening of a server nothing is known of yet but how it stands */
        public static @NonNull Opening unheard(@NonNull String key, @NonNull String name, @Nullable String country,
                                               @NonNull PlateState state) {
            return new Opening(new Server(key, name, country, state.storageKey(), null, null,
                new Today(null, null, null, null, null), null), List.of(), null, List.of(), null);
        }
    }

    /**
     * A server of the deck.
     *
     * @param key          what its own calls name it by as their origin
     * @param country      the country it stands in; null when that is not known
     * @param state        the {@link PlateState}'s key
     * @param lastMinute   its requests in the minute before the page opened, a rate until the picture heard a minute;
     *                     null when nothing counted them
     * @param kernelMinute packets its kernel drops a minute by rule; null while nothing counts them
     * @param today        what was counted there today before the page opened
     * @param report       its traffic report's address; null for a reader without one
     */
    @HawkeyeClass
    public record Server(@NonNull String key, @NonNull String name, @Nullable String country, @NonNull String state,
                         @Nullable Long lastMinute, @Nullable List<Packets> kernelMinute, @NonNull Today today,
                         @Nullable String report) {

        public Server {
            kernelMinute = kernelMinute == null ? null : List.copyOf(kernelMinute);
        }

        /** @return the same as its reader's server knows it: where it stands, and where its report is */
        public @NonNull Server standing(@Nullable String country, @Nullable String report) {
            return new Server(this.key, this.name, country, this.state, this.lastMinute, this.kernelMinute, this.today,
                report);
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
     * What came from a country and was stopped at the opening's server in one minute, which began at {@code second}.
     *
     * @param attacks the attacks refused, those at the door left out
     */
    @HawkeyeClass
    public record Before(long second, @NonNull String country, long attacks, long door, long banned) {
    }

    /**
     * Something that was stopped before the page opened, at the opening's server.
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
