package be.elevenways.hohenheim.traffic.map;

import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHit;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import be.elevenways.zenit.traffic.common.LiveTally;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the world map counts: each server's and each country's last minute, the attacks of the last ten, today, and the
 * requests that set off as dots.
 *
 * AIDEV-NOTE: figures read the frames' whole counts (LiveSource.requests and its tallies), never the hits a frame has
 * room for. A dot stands for 1, 10 or 100 ordinary requests by how many its country sends that server, so a crowded
 * second flies no more dots than a quiet one; what a unit has not filled waits for the next second. An attack is
 * always one mark and is counted as it LANDS ({@link #land}), so the plate, the lists and the skull agree; one the
 * frame had no room for is counted at once. A request stopped at the door is no attack refused: its server counts it
 * apart, while its country's list holds both. A verdict this build does not know is a request and nothing more.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorldMapModel {

    /** The seconds a rate is over, and the seconds the attacks by country are over. */
    static final int MINUTE = 60;
    static final int ATTACKS_SECONDS = 600;

    /** How many of the latest attacks are kept for the page's ticker. */
    static final int EVENTS = 5;

    /** Requests a second from one country to one server up to which a dot is one, and is ten; a hundred past both. */
    static final double SINGLES = 1.5;
    static final double TENS = 15;

    /** How much of what was stopped in the ten minutes is kept one by one, for the sheets. */
    static final int TOLD = 1_000;

    /** How many flights may wait to be drawn; past it a hidden page's oldest are landed unseen. */
    static final int WAITING = 400;

    /** A server of the deck and what it counts. */
    static final class Plate {
        final WorldMapView.@NonNull Server server;
        final SecondCounts requests = new SecondCounts(MINUTE);
        final SecondCounts attacks = new SecondCounts(MINUTE);
        final SecondCounts door = new SecondCounts(MINUTE);
        /** What was stopped there in the last ten minutes. */
        final Stopped lately = new Stopped();
        /** Packets the kernel dropped by rule in the last minute read; empty while nothing read them. */
        final Map<String, Long> kernel = new HashMap<>();
        long kernelSecond = Long.MIN_VALUE;
        long kernelSince;

        Plate(WorldMapView.@NonNull Server server) {
            this.server = server;
            if (server.kernelMinute() != null) {
                server.kernelMinute().forEach(read -> this.kernel.put(read.rule(), read.count()));
            }
        }

        /** @return the packets of every rule in the last minute read; null while nothing read them */
        @Nullable Long packets() {
            return this.kernel.isEmpty() ? null
                : Long.valueOf(this.kernel.values().stream().mapToLong(Long::longValue).sum());
        }
    }

    /** What was stopped in the last ten minutes: attacks refused, banned addresses at the door, addresses banned. */
    static final class Stopped {
        final SecondCounts refused = new SecondCounts(ATTACKS_SECONDS);
        final SecondCounts door = new SecondCounts(ATTACKS_SECONDS);
        final SecondCounts banned = new SecondCounts(ATTACKS_SECONDS);

        void add(WorldMapView.@NonNull Before minute) {
            this.refused.add(minute.second(), minute.attacks());
            this.door.add(minute.second(), minute.door());
            this.banned.add(minute.second(), minute.banned());
        }

        void add(long second, @NonNull HitVerdict verdict) {
            switch (verdict) {
                case ATTACK -> this.refused.add(second, 1);
                case DOOR -> this.door.add(second, 1);
                case BANNED -> this.banned.add(second, 1);
                case OWN -> { }
            }
        }
    }

    /** A country that sent something, and what it sent. */
    static final class Lane {
        final @NonNull String code;
        final SecondCounts ordinary = new SecondCounts(MINUTE);
        final SecondCounts judged = new SecondCounts(MINUTE);
        final Stopped lately = new Stopped();
        /** Per server, the ordinary requests its next dot still waits to be filled with. */
        final Map<String, Owed> owed = new HashMap<>();
        long lastSecond = Long.MIN_VALUE;
        long lastJudged = Long.MIN_VALUE;

        Lane(@NonNull String code) {
            this.code = code;
        }
    }

    /** What one country sends one server. */
    static final class Owed {
        final SecondCounts sent = new SecondCounts(MINUTE);
        /** Every request a site of it answered, the attacks among them. */
        final SecondCounts asked = new SecondCounts(MINUTE);
        long waiting;
    }

    /**
     * Something that sets off.
     *
     * @param lane     the country it comes from; null for a call between two of our servers
     * @param from     the server a call of ours comes from; null for anything else
     * @param verdict  null for ordinary requests
     * @param weight   how many requests it stands for
     * @param offsetMs how far into its second it leaves
     * @param hit      the judged request; null for a dot
     * @param place    where it was stopped when that was no site
     */
    record Birth(@NonNull Plate to, @Nullable Lane lane, @Nullable Plate from, @Nullable HitVerdict verdict,
                 int weight, double offsetMs, @Nullable LiveHit hit, @Nullable StoppedAt place) {
    }

    /**
     * What landed judged, as the page tells it; {@code place} is null for a request a site answered.
     *
     * @param key    its own, among all this model tells
     * @param server the key of the server it reached
     */
    record Event(long key, @NonNull Instant at, @NonNull String country, @NonNull HitVerdict verdict,
                 WorldMapView.@NonNull Server server,
                 @Nullable StoppedAt place, @NonNull String method, @NonNull String asked, @Nullable String visitor) {
    }

    private final Map<String, Plate> plates = new LinkedHashMap<>();
    private final Map<String, Lane> lanes = new HashMap<>();
    /** The calls between our servers, by the servers they go from and to. */
    private final Map<List<String>, SecondCounts> own = new LinkedHashMap<>();
    /** The newest first, by when each happened: one second's land together, in no order of their own. */
    private final List<Event> events = new ArrayList<>();
    /** Everything judged of the last ten minutes that was told one by one, before the page opened too; newest first. */
    private final List<Event> told = new ArrayList<>();
    private long tellings;
    private List<Birth> births = new ArrayList<>();
    private long first = Long.MIN_VALUE;
    private long latest = Long.MIN_VALUE;
    private long requestsSince;
    private long attacksSince;
    private long bannedSince;
    private long doorSince;
    private long scattered;
    private boolean knowsBefore;

    /** @param before what was stopped in the ten minutes before, null when that is not known */
    public WorldMapModel(@NonNull List<WorldMapView.Server> servers, @Nullable List<WorldMapView.Before> before) {
        this(servers);
        this.knowsBefore = before != null;
        for (WorldMapView.Before minute : before == null ? List.<WorldMapView.Before>of() : before) {
            this.lane(minute.country()).lately.add(minute);
            Plate plate = this.plates.get(minute.server());
            if (plate != null) {
                plate.lately.add(minute);
            }
        }
    }

    /** Takes what was stopped one by one before the page opened, oldest first, at the first plate's server. */
    void tellBefore(@NonNull List<WorldMapView.Told> before) {
        WorldMapView.Server server = this.plates.values().iterator().next().server;
        for (WorldMapView.Told each : before) {
            StoppedAt place = StoppedAt.ofKey(each.place());
            if (place != null && place.verdict() != null) {
                this.tell(this.told, TOLD, new Event(this.tellings++, each.at(), each.country(), place.verdict(),
                    server, place == StoppedAt.SITE ? null : place, each.method(), each.asked(), each.visitor()));
            }
        }
    }

    /** Keeps an event in a list of the newest first, by when each happened. */
    private void tell(@NonNull List<Event> events, int most, @NonNull Event event) {
        int newer = 0;
        while (newer < events.size() && events.get(newer).at().isAfter(event.at())) {
            newer++;
        }
        events.add(newer, event);
        if (events.size() > most) {
            events.removeLast();
        }
    }

    public WorldMapModel(@NonNull List<WorldMapView.Server> servers) {
        for (WorldMapView.Server server : servers) {
            this.plates.put(server.key(), new Plate(server));
        }
    }

    /** Counts a server's frame and sets off what flies; a frame of a server without a plate is nobody's to see. */
    public void accept(@NonNull String server, @NonNull LiveHits frame) {
        Plate plate = this.plates.get(server);
        if (plate == null) {
            return;
        }
        long second = frame.second();
        if (this.first == Long.MIN_VALUE) {
            this.first = second;
            // From here on the frames tell it themselves.
            this.told.removeIf(event -> event.at().getEpochSecond() >= second);
        }
        this.latest = Math.max(this.latest, second);
        Map<String, Long> ordinary = new LinkedHashMap<>();
        for (LiveSource source : frame.sources()) {
            StoppedAt place = StoppedAt.ofSource(source.source());
            if (place == StoppedAt.KERNEL) {
                if (second - plate.kernelSecond > 5 || plate.kernelSecond == Long.MIN_VALUE) {
                    // A new minute's reading: a rule that is not read any more is gone.
                    plate.kernel.clear();
                }
                plate.kernelSecond = second;
                plate.kernel.merge(StoppedAt.ruleOf(source.source()), source.bytesSent(), Long::sum);
                plate.kernelSince += source.bytesSent();
                continue;
            }
            if (place == null) {
                plate.requests.add(second, source.requests());
                this.requestsSince += source.requests();
            }
            Map<HitFacts, Long> judged = new LinkedHashMap<>();
            long told = 0;
            for (LiveTally tally : source.tallies()) {
                told += tally.count();
                if (tally.facts().verdict() == null) {
                    ordinary.merge(countryOf(tally.facts()), tally.count(), Long::sum);
                } else {
                    judged.put(tally.facts(), tally.count());
                }
            }
            if (place == null && source.requests() > told) {
                ordinary.merge(WorldMapView.Place.UNKNOWN, source.requests() - told, Long::sum);
            }
            this.judged(plate, second, source, place, judged);
        }
        ordinary.forEach((country, count) -> this.ordinary(plate, second, country, count));
        if (this.births.size() > WAITING) {
            // A page nobody looks at draws nothing: what waited longest lands unseen, counted all the same.
            List<Birth> late = this.births.subList(0, this.births.size() - WAITING);
            late.forEach(this::land);
            this.births = new ArrayList<>(this.births.subList(late.size(), this.births.size()));
        }
    }

    private void judged(@NonNull Plate plate, long second, @NonNull LiveSource source,
                        @Nullable StoppedAt place, @NonNull Map<HitFacts, Long> judged) {
        for (LiveHit hit : source.hits()) {
            Long left = judged.get(hit.facts());
            if (hit.facts().verdict() == null || left == null) {
                continue;
            }
            judged.put(hit.facts(), left - 1);
            this.judgedOne(plate, second, hit.facts(), hit, place);
        }
        judged.forEach((facts, left) -> {
            // Those the frame had no room for are counted and land at once.
            for (long i = 0; i < left; i++) {
                this.judgedOne(plate, second, facts, null, place);
            }
        });
    }

    private void judgedOne(@NonNull Plate plate, long second, @NonNull HitFacts facts, @Nullable LiveHit hit,
                           @Nullable StoppedAt place) {
        HitVerdict verdict = HitVerdict.of(String.valueOf(facts.verdict()));
        if (verdict == null) {
            return;
        }
        Birth birth;
        if (verdict == HitVerdict.OWN) {
            // One of ours that has no plate here, or this server calling itself: a loop over the plate it reached.
            Plate known = facts.origin() == null ? null : this.plates.get(facts.origin());
            Plate from = known == null ? plate : known;
            this.own.computeIfAbsent(List.of(from.server.key(), plate.server.key()), pair -> new SecondCounts(MINUTE))
                .add(second, 1);
            birth = new Birth(plate, null, from, verdict, 1, offset(hit, second), hit, place);
        } else {
            Lane lane = this.lane(countryOf(facts));
            if (place == null) {
                lane.owed.computeIfAbsent(plate.server.key(), key -> new Owed()).asked.add(second, 1);
            }
            if (verdict != HitVerdict.BANNED) {
                // A ban is told beside the attack it was earned with, never as one more.
                lane.judged.add(second, 1);
            }
            lane.lastSecond = second;
            lane.lastJudged = second;
            birth = new Birth(plate, lane, null, verdict, 1, offset(hit, second), hit, place);
        }
        if (hit == null) {
            this.land(birth);
        } else {
            this.births.add(birth);
        }
    }

    private void ordinary(@NonNull Plate plate, long second, @NonNull String country, long count) {
        Lane lane = this.lane(country);
        lane.ordinary.add(second, count);
        lane.lastSecond = second;
        Owed owed = lane.owed.computeIfAbsent(plate.server.key(), key -> new Owed());
        owed.sent.add(second, count);
        owed.asked.add(second, count);
        owed.waiting += count;
        // Over ten seconds at least: a first second alone says nothing of a rate.
        double perSecond = (double) owed.sent.sum(second) / Math.max(10, Math.min(MINUTE, this.heard()));
        int unit = perSecond <= SINGLES ? 1 : perSecond <= TENS ? 10 : 100;
        while (owed.waiting >= unit) {
            owed.waiting -= unit;
            // Spread over the second by the golden share, so a steady stream never leaves in a row.
            double scatter = this.scattered++ * 0.6180339887;
            this.births.add(new Birth(plate, lane, null, null, unit, (scatter - Math.floor(scatter)) * 1_000, null,
                null));
        }
    }

    /** Counts a judged request where it lands and tells the ticker; anything else lands uncounted. */
    void land(@NonNull Birth birth) {
        HitVerdict verdict = birth.verdict();
        Lane lane = birth.lane();
        if (verdict == null || lane == null) {
            return;
        }
        long second = this.latest;
        switch (verdict) {
            case OWN -> {
                return;
            }
            case ATTACK -> {
                birth.to().attacks.add(second, 1);
                this.attacksSince++;
            }
            case BANNED -> {
                this.bannedSince++;
            }
            case DOOR -> {
                birth.to().door.add(second, 1);
                this.doorSince++;
            }
        }
        lane.lately.add(second, verdict);
        birth.to().lately.add(second, verdict);
        LiveHit hit = birth.hit();
        if (hit != null) {
            StoppedAt.Banned banned = birth.place() != StoppedAt.BAN || hit.visitor() == null ? null
                : StoppedAt.Banned.parse(hit.visitor());
            Event event = new Event(this.tellings++, Instant.ofEpochMilli(hit.at()), lane.code, verdict,
                birth.to().server, birth.place(), hit.method(), banned == null ? hit.path() : banned.reason(),
                banned == null ? hit.visitor() : banned.visitor());
            this.tell(this.events, EVENTS, event);
            this.tell(this.told, TOLD, event);
        }
    }

    /** @return what sets off since the last call, oldest first */
    @NonNull List<Birth> takeBirths() {
        List<Birth> taken = this.births;
        this.births = new ArrayList<>();
        return taken;
    }

    /** Lands everything that waits to set off, unseen: a paused or still picture flies nothing and counts all. */
    void landBirths() {
        this.takeBirths().forEach(this::land);
    }

    @NonNull Collection<Plate> plates() {
        return this.plates.values();
    }

    @NonNull Collection<Lane> lanes() {
        return this.lanes.values();
    }

    /** @return what a country sent, null while it sent nothing */
    @Nullable Lane laneOf(@NonNull String country) {
        return this.lanes.get(country);
    }

    /** @return the calls between our servers a minute, by the servers they go from and to */
    @NonNull Map<List<String>, SecondCounts> own() {
        return this.own;
    }

    @NonNull Plate plate(@NonNull String server) {
        Plate plate = this.plates.get(server);
        if (plate == null) {
            throw new IllegalArgumentException("No plate of " + server);
        }
        return plate;
    }

    @NonNull Collection<Event> events() {
        return this.events;
    }

    /** @return what was judged in the last ten minutes, one by one, the newest first */
    @NonNull List<Event> told() {
        long oldest = this.latest - ATTACKS_SECONDS;
        while (this.latest != Long.MIN_VALUE && !this.told.isEmpty()
                && this.told.getLast().at().getEpochSecond() <= oldest) {
            this.told.removeLast();
        }
        return this.told;
    }

    /** @return what a country asked the sites of a server in the last minute */
    long asked(@NonNull Lane lane, @NonNull Plate plate) {
        Owed owed = lane.owed.get(plate.server.key());
        return owed == null || this.latest == Long.MIN_VALUE ? 0 : owed.asked.sum(this.latest);
    }

    /** @return the latest second heard, {@code Long.MIN_VALUE} before the first */
    long latest() {
        return this.latest;
    }

    /** @return whether the attacks of before the page opened are counted too */
    boolean knowsBefore() {
        return this.knowsBefore;
    }

    /** @return the first second heard */
    long first() {
        return this.first;
    }

    /** @return the seconds from the first heard to the latest, the latest one included */
    long heard() {
        return this.first == Long.MIN_VALUE ? 0 : this.latest - this.first + 1;
    }

    /** @return the server's requests in the last minute, the minute before the page opened standing in for its part */
    long perMinute(@NonNull Plate plate) {
        long before = Math.max(0, MINUTE - this.heard());
        return Math.round((double) plate.server.lastMinute() * before / MINUTE) + (this.heard() == 0 ? 0
            : plate.requests.sum(this.latest));
    }

    long perMinute() {
        long sum = 0;
        for (Plate plate : this.plates.values()) {
            sum += this.perMinute(plate);
        }
        return sum;
    }

    /** @return what the page says of the model now, its countries by code, outside a picture */
    public @NonNull WorldMapSummary summary() {
        return this.summary(WorldMapPick.NONE);
    }

    /** @return the same with the sheet of what is pressed, which offers nothing */
    public @NonNull WorldMapSummary summary(@NonNull WorldMapPick pick) {
        return WorldMapSummary.of(this, null, Map.of(), null, false, pick);
    }

    /** @return today's figures over every plate, each one null while no server counts it */
    public WorldMapView.@NonNull Today today() {
        Long requests = null;
        Long attacks = null;
        Long banned = null;
        Long door = null;
        Long kernel = null;
        for (Plate plate : this.plates.values()) {
            WorldMapView.Today today = plate.server.today();
            requests = sum(requests, today.requests());
            attacks = sum(attacks, today.attacks());
            banned = sum(banned, today.banned());
            door = sum(door, today.door());
            kernel = sum(kernel, plate.kernelSecond == Long.MIN_VALUE ? today.kernel()
                : Long.valueOf((today.kernel() == null ? 0 : today.kernel()) + plate.kernelSince));
        }
        return new WorldMapView.Today(plus(requests, this.requestsSince), plus(attacks, this.attacksSince),
            plus(banned, this.bannedSince), plus(door, this.doorSince), kernel);
    }

    private static @Nullable Long sum(@Nullable Long one, @Nullable Long other) {
        return one == null ? other : other == null ? one : Long.valueOf(one + other);
    }

    private static @Nullable Long plus(@Nullable Long before, long since) {
        return before == null ? null : Long.valueOf(before + since);
    }

    private @NonNull Lane lane(@NonNull String country) {
        return this.lanes.computeIfAbsent(country, Lane::new);
    }

    private static @NonNull String countryOf(@NonNull HitFacts facts) {
        return facts.origin() == null ? WorldMapView.Place.UNKNOWN : facts.origin();
    }

    /** @return how far into its frame's second a hit was; one counted late leaves at once */
    private static double offset(@Nullable LiveHit hit, long second) {
        return hit == null ? 0 : Math.max(0, Math.min(999, hit.at() - second * 1_000));
    }
}
