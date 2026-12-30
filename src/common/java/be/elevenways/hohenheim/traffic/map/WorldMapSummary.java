package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the page says beside the world map, as the picture last drew it.
 *
 * @param latest       the second it was drawn at, null before the first was heard
 * @param attacksSince since when the attacks by country are counted, null once that is the whole ten minutes
 * @param attacks      the countries most attacks came from, the most first
 * @param events       the latest judged requests, the newest first
 * @param servers      each server's last minute
 * @param minuteAttacks the attacks of the last minute, for a reader who is told them
 * @param picture      the picture in words, null before it was drawn
 * @param ended        whether the server ended the link
 * @param speak        whether a screen reader is told the minute now
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapSummary(@Nullable Instant latest, @Nullable Instant attacksSince, @NonNull List<Country> attacks,
                              @NonNull List<Event> events, @NonNull List<Server> servers, long minuteAttacks,
                              @Nullable String picture, boolean ended, boolean speak) {

    /** How often a screen reader is told the minute, in seconds. */
    static final int SPEAK_EVERY = 15;
    /** How many countries the page lists. */
    static final int COUNTRIES = 6;

    public WorldMapSummary {
        attacks = List.copyOf(attacks);
        events = List.copyOf(events);
        servers = List.copyOf(servers);
    }

    /** A country's attacks; {@code share} is its part of the most any sent, 1 to 100. */
    @HawkeyeClass
    public record Country(@NonNull String code, @NonNull String name, long count, int share, long banned) {
    }

    /**
     * What landed judged; its {@code verdict} is the {@link HitVerdict}'s key and its country {@code ?} when unknown.
     *
     * @param asked    the request, or why an address was banned; empty where neither is told
     * @param login    for a failed login, {@link StoppedAt#UNKNOWN_NAME} or {@link StoppedAt#SIGN_IN}
     * @param banHours how long an address was banned when that is under two days, else {@code banDays}
     */
    @HawkeyeClass
    public record Event(@NonNull String key, @NonNull Instant at, @NonNull String country, @Nullable String visitor,
                        @NonNull String server, @NonNull String asked, @Nullable String login, @NonNull String verdict,
                        @Nullable Long banHours, @Nullable Long banDays) {
    }

    @HawkeyeClass
    public record Server(@NonNull String key, @NonNull String name, @Nullable String country, long requests,
                         long attacks) {
    }

    static @NonNull WorldMapSummary of(@NonNull WorldMapModel model, @NonNull Map<String, String> names,
                                       @Nullable String picture, boolean ended) {
        long latest = model.latest();
        boolean heard = model.heard() > 0;
        List<Country> attacks = new ArrayList<>();
        long most = 1;
        if (heard) {
            List<WorldMapModel.Lane> lanes = new ArrayList<>(model.lanes());
            lanes.removeIf(lane -> lane.attacks.sum(latest) == 0);
            lanes.sort((one, other) -> {
                int byCount = Long.compare(other.attacks.sum(latest), one.attacks.sum(latest));
                return byCount != 0 ? byCount : one.code.compareTo(other.code);
            });
            for (WorldMapModel.Lane lane : lanes.subList(0, Math.min(COUNTRIES, lanes.size()))) {
                long count = lane.attacks.sum(latest);
                most = Math.max(most, count);
                attacks.add(new Country(lane.code, names.getOrDefault(lane.code, lane.code), count,
                    (int) Math.max(3, Math.round(100.0 * count / most)), lane.banned.sum(latest)));
            }
        }
        List<Event> events = new ArrayList<>();
        for (WorldMapModel.Event event : model.events()) {
            boolean ban = event.place() == StoppedAt.BAN;
            long hours = ban ? Long.parseLong(event.method()) : 0;
            // A ban's reason stands beside its address; a wall screen, shown no address, says the length alone.
            String asked = ban ? event.visitor() == null ? "" : event.asked()
                : event.place() == StoppedAt.SSH ? "" : (event.method() + " " + event.asked()).strip();
            events.add(new Event(event.at().toEpochMilli() + event.country() + event.verdict() + event.asked() + event.visitor(),
                event.at(), event.country().equals(WorldMapView.Place.UNKNOWN) ? "?" : event.country(),
                event.visitor(), event.server(), asked,
                event.place() == StoppedAt.SSH ? event.asked() : null, event.verdict().storageKey(),
                ban && hours < 48 ? Long.valueOf(hours) : null, ban && hours >= 48 ? Long.valueOf(hours / 24) : null));
        }
        List<Server> servers = new ArrayList<>();
        long minuteAttacks = 0;
        for (WorldMapModel.Plate plate : model.plates()) {
            long stopped = heard ? plate.attacks.sum(latest) : 0;
            minuteAttacks += stopped;
            servers.add(new Server(plate.server.key(), plate.server.name(), plate.server.country(),
                model.perMinute(plate), stopped));
        }
        return new WorldMapSummary(heard ? Instant.ofEpochSecond(latest) : null,
            heard && !model.knowsBefore() && model.heard() < WorldMapModel.ATTACKS_SECONDS ? Instant.ofEpochSecond(model.first()) : null,
            attacks, events, servers, minuteAttacks, picture, ended, heard && latest % SPEAK_EVERY == 0);
    }
}
