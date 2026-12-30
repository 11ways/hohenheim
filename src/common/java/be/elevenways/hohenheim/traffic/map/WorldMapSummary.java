package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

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
 * @param country      the sheet of the country that is pressed, null while none is
 * @param server       the sheet of the server that is pressed, null while none is
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapSummary(@Nullable Instant latest, @Nullable Instant attacksSince, @NonNull List<Country> attacks,
                              @NonNull List<Event> events, @NonNull List<Server> servers, long minuteAttacks,
                              @Nullable String picture, boolean ended, boolean speak,
                              @Nullable CountrySheet country, @Nullable ServerSheet server) {

    /** How often a screen reader is told the minute, in seconds. */
    static final int SPEAK_EVERY = 15;
    /** How many countries the page lists. */
    static final int COUNTRIES = 6;
    /** How many countries a server's sheet lists, and how many events a sheet opens with and lists at most. */
    static final int FROM = 4;
    static final int FEW = 4;
    static final int EVERY = 300;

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
     * @param banHours how long an address was banned when that is no two whole days or more, else {@code banDays}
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

    /** A name with what it counts; {@code share} is its part of the most any beside it counts, 1 to 100. */
    @HawkeyeClass
    public record Share(@NonNull String key, @NonNull String name, long count, int share) {
    }

    /**
     * What was stopped of a country or at a server in the last ten minutes.
     *
     * @param since   since when it is counted, null once that is the whole ten minutes
     * @param refused attacks refused, those at the door left out
     * @param events  the latest one by one, or every one that is asked for
     * @param told    how many are known one by one
     * @param whole   whether those are all that were counted
     */
    @HawkeyeClass
    public record Stopped(@Nullable Instant since, long refused, long banned, long door, @NonNull List<Event> events,
                          long told, boolean whole) {

        public Stopped {
            events = List.copyOf(events);
        }
    }

    /**
     * A country that is pressed.
     *
     * @param since     since when its requests are counted, null once that is the whole last minute
     * @param servers   the servers it asked in that minute, the most asked first
     * @param signedIn  from how many of its addresses somebody signed in within 30 days; null when not known
     * @param gone      whether the kernel refuses it already
     * @param refuse    the settings with the country added to the refused ones, unsaved; null when not offered
     * @param addresses where an address refuses it for itself; null with {@code refuse}
     */
    @HawkeyeClass
    public record CountrySheet(@NonNull String code, @NonNull String name, @Nullable Instant since, long requests,
                               @NonNull List<Share> servers, @NonNull Stopped stopped, @Nullable Long signedIn,
                               boolean gone, @Nullable String refuse, @Nullable String addresses) {

        public CountrySheet {
            servers = List.copyOf(servers);
        }
    }

    /**
     * A server that is pressed.
     *
     * @param place   the country it stands in, by name
     * @param kernel  the packets its kernel dropped in the last minute read, null while nothing reads them
     * @param packets the same by rule, in {@link WorldMapView#RULES}' order
     * @param since   since when its requests are counted by country, null once that is the whole last minute
     * @param from    the countries that ask it most
     * @param report  its traffic report's address
     */
    @HawkeyeClass
    public record ServerSheet(@NonNull String key, @NonNull String name, @Nullable String place, long requests,
                              @NonNull Stopped stopped, @Nullable Long kernel,
                              @NonNull List<WorldMapView.Packets> packets, @Nullable Instant since,
                              @NonNull List<Share> from, @Nullable String report) {

        public ServerSheet {
            packets = List.copyOf(packets);
            from = List.copyOf(from);
        }
    }

    /** @param view what the page was opened with, null outside a page: a sheet then offers nothing */
    static @NonNull WorldMapSummary of(@NonNull WorldMapModel model, @Nullable WorldMapView view,
                                       @NonNull Map<String, String> names, @Nullable String picture, boolean ended,
                                       @NonNull WorldMapPick pick) {
        long latest = model.latest();
        boolean heard = model.heard() > 0;
        List<Country> attacks = new ArrayList<>();
        long most = 1;
        if (heard) {
            List<WorldMapModel.Lane> lanes = new ArrayList<>(model.lanes());
            lanes.removeIf(lane -> stopped(lane, latest) == 0);
            lanes.sort((one, other) -> {
                int byCount = Long.compare(stopped(other, latest), stopped(one, latest));
                return byCount != 0 ? byCount : one.code.compareTo(other.code);
            });
            for (WorldMapModel.Lane lane : lanes.subList(0, Math.min(COUNTRIES, lanes.size()))) {
                long count = stopped(lane, latest);
                most = Math.max(most, count);
                attacks.add(new Country(lane.code, names.getOrDefault(lane.code, lane.code), count,
                    (int) Math.max(3, Math.round(100.0 * count / most)), lane.lately.banned.sum(latest)));
            }
        }
        List<Event> events = new ArrayList<>();
        for (WorldMapModel.Event event : model.events()) {
            events.add(told(event));
        }
        List<Server> servers = new ArrayList<>();
        long minuteAttacks = 0;
        for (WorldMapModel.Plate plate : model.plates()) {
            long stopped = heard ? plate.attacks.sum(latest) : 0;
            minuteAttacks += stopped;
            servers.add(new Server(plate.server.key(), plate.server.name(), plate.server.country(),
                model.perMinute(plate), stopped));
        }
        return new WorldMapSummary(heard ? Instant.ofEpochSecond(latest) : null, stoppedSince(model), attacks, events,
            servers, minuteAttacks, picture, ended, heard && latest % SPEAK_EVERY == 0,
            pick.country() == null ? null : countrySheet(model, view, names, pick.country(), pick.every()),
            pick.server() == null ? null : serverSheet(model, names, model.plate(pick.server()), pick.every()));
    }

    /** @return what the lists count of a country: its attacks refused and what the door stopped of it */
    private static long stopped(WorldMapModel.@NonNull Lane lane, long second) {
        return lane.lately.refused.sum(second) + lane.lately.door.sum(second);
    }

    private static @Nullable Instant stoppedSince(@NonNull WorldMapModel model) {
        return model.heard() > 0 && !model.knowsBefore() && model.heard() < WorldMapModel.ATTACKS_SECONDS
            ? Instant.ofEpochSecond(model.first()) : null;
    }

    private static @Nullable Instant minuteSince(@NonNull WorldMapModel model) {
        return model.heard() > 0 && model.heard() < WorldMapModel.MINUTE ? Instant.ofEpochSecond(model.first()) : null;
    }

    private static @NonNull Event told(WorldMapModel.@NonNull Event event) {
        boolean ban = event.place() == StoppedAt.BAN;
        long hours = ban ? Long.parseLong(event.method()) : 0;
        boolean inDays = hours >= 48 && hours % 24 == 0;
        // A ban's reason stands beside its address; a wall screen, shown no address, says the length alone.
        String asked = ban ? event.visitor() == null ? "" : event.asked()
            : event.place() == StoppedAt.SSH ? "" : (event.method() + " " + event.asked()).strip();
        return new Event(String.valueOf(event.key()),
            event.at(), event.country().equals(WorldMapView.Place.UNKNOWN) ? "?" : event.country(),
            event.visitor(), event.server().name(), asked,
            event.place() == StoppedAt.SSH ? event.asked() : null, event.verdict().storageKey(),
            ban && !inDays ? Long.valueOf(hours) : null, inDays ? Long.valueOf(hours / 24) : null);
    }

    private static @NonNull CountrySheet countrySheet(@NonNull WorldMapModel model, @Nullable WorldMapView view,
                                                      @NonNull Map<String, String> names, @NonNull String code,
                                                      boolean every) {
        WorldMapModel.Lane lane = model.laneOf(code);
        Map<String, Long> asked = new HashMap<>();
        Map<String, String> servers = new HashMap<>();
        long requests = 0;
        for (WorldMapModel.Plate plate : model.plates()) {
            long count = lane == null ? 0 : model.asked(lane, plate);
            requests += count;
            if (count > 0) {
                asked.put(plate.server.key(), count);
                servers.put(plate.server.key(), plate.server.name());
            }
        }
        boolean gone = view != null && view.refused().contains(code);
        boolean offered = view != null && view.refuse() != null && !gone
            && !code.equals(WorldMapView.Place.UNKNOWN);
        Long signedIn = null;
        if (view != null && view.signedIn() != null && !code.equals(WorldMapView.Place.UNKNOWN)) {
            signedIn = 0L;
            for (WorldMapView.SignedIn each : view.signedIn()) {
                signedIn = each.country().equals(code) ? each.addresses() : signedIn;
            }
        }
        return new CountrySheet(code, names.getOrDefault(code, code), minuteSince(model), requests,
            shares(asked, servers, Integer.MAX_VALUE),
            stoppedOf(model, lane == null ? null : lane.lately, event -> event.country().equals(code), every), signedIn,
            gone, offered ? CmsRoutes.addingTo(view.refuse().address(), view.refuse().path(), code) : null,
            offered ? view.addresses() : null);
    }

    private static @NonNull ServerSheet serverSheet(@NonNull WorldMapModel model, @NonNull Map<String, String> names,
                                                    WorldMapModel.@NonNull Plate plate, boolean every) {
        Map<String, Long> asked = new HashMap<>();
        for (WorldMapModel.Lane lane : model.lanes()) {
            long count = model.asked(lane, plate);
            if (count > 0) {
                asked.put(lane.code, count);
            }
        }
        List<WorldMapView.Packets> packets = new ArrayList<>();
        for (String rule : WorldMapView.RULES) {
            Long count = plate.kernel.get(rule);
            if (count != null) {
                packets.add(new WorldMapView.Packets(rule, count));
            }
        }
        String country = plate.server.country();
        return new ServerSheet(plate.server.key(), plate.server.name(),
            country == null ? null : names.getOrDefault(country, country), model.perMinute(plate),
            stoppedOf(model, plate.lately, event -> event.server().key().equals(plate.server.key()), every),
            plate.packets(), packets, minuteSince(model), shares(asked, names, FROM), plate.server.report());
    }

    private static @NonNull Stopped stoppedOf(@NonNull WorldMapModel model, WorldMapModel.@Nullable Stopped counted,
                                              @NonNull Predicate<WorldMapModel.Event> wanted, boolean every) {
        long second = model.latest();
        boolean known = counted != null && second != Long.MIN_VALUE;
        long refused = known ? counted.refused.sum(second) : 0;
        long banned = known ? counted.banned.sum(second) : 0;
        long door = known ? counted.door.sum(second) : 0;
        List<Event> events = new ArrayList<>();
        long told = 0;
        for (WorldMapModel.Event event : model.told()) {
            if (wanted.test(event)) {
                told++;
                if (events.size() < (every ? EVERY : FEW)) {
                    events.add(told(event));
                }
            }
        }
        long listed = Math.min(told, EVERY);
        return new Stopped(stoppedSince(model), refused, banned, door, events, listed,
            listed >= refused + banned + door);
    }

    /** @return the counts by name, the largest first, equal ones by name */
    private static @NonNull List<Share> shares(@NonNull Map<String, Long> counts, @NonNull Map<String, String> names,
                                               int most) {
        List<Share> shares = new ArrayList<>();
        long largest = counts.values().stream().mapToLong(Long::longValue).max().orElse(1);
        counts.forEach((key, count) -> shares.add(new Share(key, names.getOrDefault(key, key), count,
            (int) Math.max(3, Math.round(100.0 * count / largest)))));
        shares.sort((one, other) -> {
            int byCount = Long.compare(other.count(), one.count());
            return byCount != 0 ? byCount : one.name().compareTo(other.name());
        });
        return shares.subList(0, Math.min(most, shares.size()));
    }
}
