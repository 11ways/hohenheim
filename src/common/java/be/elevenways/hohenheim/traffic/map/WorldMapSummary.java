package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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
 * @param servers      each server's last minute, in the order of the plates
 * @param live         how many of them tell their traffic now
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
                              @NonNull List<Event> events, @NonNull List<Server> servers, int live, long minuteAttacks,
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

    /** A server; {@code state} is the {@link PlateState}'s key, and its requests are null while they are not known. */
    @HawkeyeClass
    public record Server(@NonNull String key, @NonNull String name, @Nullable String country, @NonNull String state,
                         @Nullable Long requests, long attacks) {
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
     * @param signedIn  from how many of its addresses somebody signed in within 30 days, by server; empty for none,
     *                  null when not known
     * @param gone      whether the kernel of every server refuses it already
     * @param goneAt    the servers whose kernel refuses it, named where there are several to tell apart
     * @param refuse    the settings of this installation with the country added to the refused ones, unsaved; null when
     *                  not offered, or refused there already
     * @param refuseAt  this installation by name where there are several servers, else null
     * @param addresses where an address refuses it for itself; null with {@code refuse}
     */
    @HawkeyeClass
    public record CountrySheet(@NonNull String code, @NonNull String name, @Nullable Instant since, long requests,
                               @NonNull List<Share> servers, @NonNull Stopped stopped,
                               @Nullable List<Share> signedIn, boolean gone, @NonNull List<String> goneAt,
                               @Nullable String refuse, @Nullable String refuseAt, @Nullable String addresses) {

        public CountrySheet {
            servers = List.copyOf(servers);
            signedIn = signedIn == null ? null : List.copyOf(signedIn);
            goneAt = List.copyOf(goneAt);
        }
    }

    /**
     * A server that is pressed.
     *
     * @param place   the country it stands in, by name
     * @param state   the {@link PlateState}'s key: of one that is not live nothing but its name is told
     * @param kernel  the packets its kernel dropped in the last minute read, null while nothing reads them
     * @param packets the same by rule, in {@link WorldMapView#RULES}' order
     * @param since   since when its requests are counted by country, null once that is the whole last minute
     * @param from    the countries that ask it most
     * @param report  its traffic report's address
     */
    @HawkeyeClass
    public record ServerSheet(@NonNull String key, @NonNull String name, @Nullable String place,
                              @NonNull String state, @Nullable Long requests,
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
                    (int) Math.max(3, Math.round(100.0 * count / most)), lane.banned(latest)));
            }
        }
        List<Event> events = new ArrayList<>();
        for (WorldMapModel.Event event : model.events()) {
            events.add(told(event));
        }
        List<Server> servers = new ArrayList<>();
        long minuteAttacks = 0;
        List<WorldMapModel.Plate> plates = new ArrayList<>(model.plates());
        if (view != null) {
            Comparator<WorldMapView.Server> order = view.westToEast();
            plates.sort((one, other) -> order.compare(one.server, other.server));
        }
        for (WorldMapModel.Plate plate : plates) {
            long stopped = heard && plate.state == PlateState.LIVE ? plate.attacks.sum(latest) : 0;
            minuteAttacks += stopped;
            servers.add(new Server(plate.server.key(), plate.server.name(), plate.server.country(),
                plate.state.storageKey(), model.perMinute(plate), stopped));
        }
        return new WorldMapSummary(heard ? Instant.ofEpochSecond(latest) : null, stoppedSince(model, null), attacks, events,
            servers, model.live(), minuteAttacks, picture, ended, heard && latest % SPEAK_EVERY == 0,
            pick.country() == null ? null : countrySheet(model, view, names, pick.country(), pick.every()),
            pick.server() == null || model.stateOf(pick.server()) == null ? null : serverSheet(model, names, model.plate(pick.server()), pick.every()));
    }

    /** @return what the lists count of a country: its attacks refused and what the door stopped of it */
    private static long stopped(WorldMapModel.@NonNull Lane lane, long second) {
        return lane.refused(second) + lane.door(second);
    }

    private static @Nullable Instant stoppedSince(@NonNull WorldMapModel model, WorldMapModel.@Nullable Plate plate) {
        return model.since(plate, WorldMapModel.ATTACKS_SECONDS, true);
    }

    private static @Nullable Instant minuteSince(@NonNull WorldMapModel model, WorldMapModel.@Nullable Plate plate) {
        return model.since(plate, WorldMapModel.MINUTE, false);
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
        // This installation's plate is dealt first: its settings are the ones a refusal opens.
        WorldMapModel.Plate here = model.plates().iterator().next();
        boolean unknown = code.equals(WorldMapView.Place.UNKNOWN);
        boolean several = model.plates().size() > 1;
        List<String> goneAt = new ArrayList<>();
        for (WorldMapModel.Plate plate : model.plates()) {
            if (plate.state == PlateState.LIVE && plate.opening.refused().contains(code)) {
                goneAt.add(plate.server.name());
            }
        }
        boolean offered = view != null && view.refuse() != null && !here.opening.refused().contains(code) && !unknown;
        long second = model.latest();
        return new CountrySheet(code, names.getOrDefault(code, code), minuteSince(model, null), requests,
            shares(asked, servers, Integer.MAX_VALUE),
            stoppedOf(model, null, lane == null || second == Long.MIN_VALUE ? NOTHING
                : new Counted(lane.refused(second), lane.banned(second), lane.door(second)),
                event -> event.country().equals(code), every),
            unknown ? null : signedIn(model, code), model.refused().contains(code), goneAt,
            offered ? CmsRoutes.addingTo(view.refuse().address(), view.refuse().path(), code) : null,
            offered && several ? here.server.name() : null, offered ? view.addresses() : null);
    }

    /**
     * @return from how many addresses of a country somebody signed in at each live server, those with none left out;
     *         null when no server knows of any and one of them does not know
     */
    private static @Nullable List<Share> signedIn(@NonNull WorldMapModel model, @NonNull String code) {
        Map<String, Long> counts = new HashMap<>();
        Map<String, String> servers = new HashMap<>();
        boolean known = true;
        for (WorldMapModel.Plate plate : model.plates()) {
            if (plate.state != PlateState.LIVE) {
                continue;
            }
            List<WorldMapView.SignedIn> told = plate.opening.signedIn();
            Long addresses = told == null ? null : Long.valueOf(0);
            for (WorldMapView.SignedIn each : told == null ? List.<WorldMapView.SignedIn>of() : told) {
                addresses = each.country().equals(code) ? each.addresses() : addresses;
            }
            known &= addresses != null;
            if (addresses != null && addresses > 0) {
                counts.put(plate.server.key(), addresses);
                servers.put(plate.server.key(), plate.server.name());
            }
        }
        return counts.isEmpty() && !known ? null : shares(counts, servers, Integer.MAX_VALUE);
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
            country == null ? null : names.getOrDefault(country, country), plate.state.storageKey(),
            model.perMinute(plate), stoppedOf(model, plate, model.latest() == Long.MIN_VALUE ? NOTHING
                : new Counted(plate.lately.refused.sum(model.latest()), plate.lately.banned.sum(model.latest()),
                    plate.lately.door.sum(model.latest())), event -> event.server().key().equals(plate.server.key()), every),
            plate.packets(), packets, minuteSince(model, plate), shares(asked, names, FROM), plate.server.report());
    }

    /** What was stopped in the ten minutes, counted. */
    private record Counted(long refused, long banned, long door) {
    }

    private static final Counted NOTHING = new Counted(0, 0, 0);

    private static @NonNull Stopped stoppedOf(@NonNull WorldMapModel model, WorldMapModel.@Nullable Plate plate,
                                              @NonNull Counted counted,
                                              @NonNull Predicate<WorldMapModel.Event> wanted, boolean every) {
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
        return new Stopped(stoppedSince(model, plate), counted.refused(), counted.banned(), counted.door(), events, listed,
            listed >= counted.refused() + counted.banned() + counted.door());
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
