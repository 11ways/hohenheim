package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.traffic.map.HitVerdict;
import be.elevenways.hohenheim.traffic.map.PlateState;
import be.elevenways.hohenheim.traffic.map.StoppedAt;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHit;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import be.elevenways.zenit.traffic.common.LiveTally;
import be.elevenways.zenit.traffic.common.StatusClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * THE shape a server's traffic crosses the link in, both ways: what a plate of a world map starts from, and a second
 * of its traffic, counted by country.
 *
 * AIDEV-NOTE: a second holds one count a country however many requests it stands for, and only what was stopped one by
 * one, {@link #MOST_ONES} at most; the rest of that is counted too. Whatever it does not hold is left out of it, so a
 * quiet second is a few bytes. What is read is another server's word: every value is taken by its kind and range, and
 * what this build cannot read is left out, never guessed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TrafficWire {

    static final String OP = "op";
    static final String OP_OPENING = "opening";
    static final String OP_WATCH = "watch";

    /** How much of what was stopped in a second is told one by one, and how many calls of one server fly as dots. */
    static final int MOST_ONES = 20;
    private static final int MOST_OWN = 3;
    private static final int MOST_LISTED = 2_000;
    private static final int MOST_TEXT = 500;
    private static final long MOST_COUNT = 1_000_000_000_000L;

    /** The members of a second: ordinary requests by country, what was stopped one by one and beyond it, the kernel's
     * packets by rule, our own servers' calls by the address they came from. */
    private static final String REQUESTS = "requests";
    private static final String ONES = "ones";
    private static final String BEYOND = "beyond";
    private static final String KERNEL = "kernel";
    private static final String OWN = "own";

    private TrafficWire() {
    }

    /** @return the shapes as the drift test pins them */
    static @NonNull List<String> shapes() {
        return List.of("traffic ops " + OP_OPENING + ' ' + OP_WATCH,
            "traffic second " + String.join(" ", REQUESTS, ONES, BEYOND, KERNEL, OWN)
                + " one=[ms place country visitor method asked]",
            "traffic opening now country lastMinute kernelMinute refused signedIn today before told"
                + " before=[second country attacks door banned] told=[ms place country visitor method asked]");
    }

    /** @return a second of every source of this server, thinned to what a map draws */
    static @NonNull Map<String, Object> second(@NonNull LiveHits frame) {
        Map<String, Long> requests = new LinkedHashMap<>();
        List<List<Object>> ones = new ArrayList<>();
        Map<String, Long> beyond = new LinkedHashMap<>();
        Map<String, Long> kernel = new LinkedHashMap<>();
        Map<String, Long> own = new LinkedHashMap<>();
        for (LiveSource source : frame.sources()) {
            StoppedAt place = StoppedAt.ofSource(source.source());
            if (place == StoppedAt.KERNEL) {
                kernel.merge(source.source().substring(source.source().indexOf('/') + 1), source.bytesSent(), Long::sum);
                continue;
            }
            String at = (place == null ? StoppedAt.SITE : place).storageKey();
            long left = place == null ? source.requests() : 0;
            Map<HitFacts, Long> judged = new LinkedHashMap<>();
            for (LiveTally tally : source.tallies()) {
                left -= tally.count();
                if (tally.facts().verdict() == null) {
                    requests.merge(country(tally.facts().origin()), tally.count(), Long::sum);
                } else {
                    judged.merge(tally.facts(), tally.count(), Long::sum);
                }
            }
            if (left > 0) {
                requests.merge(WorldMapView.Place.UNKNOWN, left, Long::sum);
            }
            for (LiveHit hit : source.hits()) {
                String verdict = hit.facts().verdict();
                if (verdict == null) {
                    continue;
                }
                if (verdict.equals(HitVerdict.OWN.storageKey())) {
                    own.merge(String.valueOf(hit.visitor()), 1L, Long::sum);
                } else if (ones.size() < MOST_ONES) {
                    ones.add(Arrays.asList(Math.floorMod(hit.at(), 1_000L), at, country(hit.facts().origin()),
                        String.valueOf(hit.visitor()), hit.method(), hit.path()));
                } else {
                    continue;
                }
                judged.merge(hit.facts(), -1L, Long::sum);
            }
            judged.forEach((facts, count) -> {
                if (count > 0) {
                    boolean ours = HitVerdict.OWN.storageKey().equals(facts.verdict());
                    (ours ? own : beyond).merge(ours ? "" : at + '/' + country(facts.origin()), count, Long::sum);
                }
            });
        }
        Map<String, Object> second = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Long>> each : List.of(Map.entry(REQUESTS, requests),
                Map.entry(BEYOND, beyond), Map.entry(KERNEL, kernel), Map.entry(OWN, own))) {
            if (!each.getValue().isEmpty()) {
                second.put(each.getKey(), each.getValue());
            }
        }
        if (!ones.isEmpty()) {
            second.put(ONES, ones);
        }
        return second;
    }

    private static @NonNull String country(@Nullable String origin) {
        return origin == null ? WorldMapView.Place.UNKNOWN : origin;
    }

    /** Who a call one of our servers made came from, as the server reading it knows. */
    interface Callers {

        /** @return the facts a call from this address is drawn with here; its origin the caller's plate, if any */
        @NonNull HitFacts of(@NonNull String address);
    }

    /** @return the second another server told, stamped as this one's {@code stamp} */
    static @NonNull LiveHits read(@NonNull Map<?, ?> told, long stamp, @NonNull Callers callers) {
        Map<HitFacts, Long> tallies = new LinkedHashMap<>();
        List<LiveHit> hits = new ArrayList<>();
        Map<StoppedAt, List<LiveHit>> stopped = new LinkedHashMap<>();
        Map<StoppedAt, Map<HitFacts, Long>> stoppedTallies = new LinkedHashMap<>();
        counts(told.get(REQUESTS)).forEach((country, count) -> tallies.merge(new HitFacts(origin(country), null), count,
            Long::sum));
        counts(told.get(OWN)).forEach((address, count) -> {
            HitFacts facts = callers.of(address);
            tallies.merge(facts, count, Long::sum);
            for (long i = 0; facts.verdict() != null && i < Math.min(MOST_OWN, count); i++) {
                hits.add(new LiveHit(stamp * 1_000 + i * 300, "", "", 0, 0, "", 0, null, facts));
            }
        });
        for (List<?> one : lists(told.get(ONES), 6, MOST_ONES)) {
            StoppedAt place = StoppedAt.ofKey(text(one.get(1)));
            HitVerdict verdict = place == null ? null : place.verdict();
            if (verdict != null && one.get(0) instanceof Number ms) {
                HitFacts facts = new HitFacts(origin(text(one.get(2))), verdict.storageKey());
                LiveHit hit = new LiveHit(stamp * 1_000 + Math.floorMod(ms.longValue(), 1_000L), text(one.get(4)),
                    text(one.get(5)), 403, 0, "", 0, text(one.get(3)), facts);
                (place == StoppedAt.SITE ? hits : stopped.computeIfAbsent(place, any -> new ArrayList<>())).add(hit);
                (place == StoppedAt.SITE ? tallies : stoppedTallies.computeIfAbsent(place, any -> new LinkedHashMap<>()))
                    .merge(facts, 1L, Long::sum);
            }
        }
        counts(told.get(BEYOND)).forEach((key, count) -> {
            int slash = key.indexOf('/');
            StoppedAt place = slash < 0 ? null : StoppedAt.ofKey(key.substring(0, slash));
            if (place != null && place.verdict() != null) {
                (place == StoppedAt.SITE ? tallies : stoppedTallies.computeIfAbsent(place, any -> new LinkedHashMap<>()))
                    .merge(new HitFacts(origin(key.substring(slash + 1)), place.verdict().storageKey()),
                        Math.min(count, 10_000), Long::sum);
            }
        });
        List<LiveSource> sources = new ArrayList<>();
        if (!tallies.isEmpty()) {
            sources.add(source("web", 0, hits, tallies));
        }
        stoppedTallies.forEach((place, counted) -> sources.add(source(place.storageKey(), 0,
            stopped.getOrDefault(place, List.of()), counted)));
        counts(told.get(KERNEL)).forEach((rule, packets) -> {
            if (WorldMapView.RULES.contains(rule)) {
                sources.add(source(StoppedAt.KERNEL.storageKey() + '/' + rule, packets, List.of(), Map.of()));
            }
        });
        // A rule that dropped nothing is read too: no packets is not the same as not read.
        if (told.get(KERNEL) instanceof Map<?, ?> read) {
            for (String rule : WorldMapView.RULES) {
                if (read.get(rule) instanceof Number none && none.longValue() == 0) {
                    sources.add(source(StoppedAt.KERNEL.storageKey() + '/' + rule, 0, List.of(), Map.of()));
                }
            }
        }
        return new LiveHits(stamp, sources);
    }

    private static @NonNull LiveSource source(@NonNull String name, long bytes, @NonNull List<LiveHit> hits,
                                              @NonNull Map<HitFacts, Long> tallies) {
        List<LiveTally> tallied = new ArrayList<>();
        tallies.forEach((facts, count) -> tallied.add(new LiveTally(facts, count)));
        return new LiveSource(name, tallies.values().stream().mapToLong(Long::longValue).sum(), bytes,
            Collections.nCopies(StatusClass.values().length, 0L), hits, List.of(), 0, tallied);
    }

    /** @return what a plate starts from, with this server's clock */
    static @NonNull Map<String, Object> opening(WorldMapView.@NonNull Opening opening, @NonNull Instant now) {
        WorldMapView.Server server = opening.server();
        WorldMapView.Today today = server.today();
        Map<String, Object> told = new LinkedHashMap<>();
        told.put("now", now.getEpochSecond());
        told.put("country", server.country());
        told.put("lastMinute", server.lastMinute());
        told.put("kernelMinute", server.kernelMinute() == null ? null : server.kernelMinute().stream()
            .collect(LinkedHashMap::new, (map, each) -> map.put(each.rule(), each.count()), Map::putAll));
        told.put("refused", opening.refused());
        told.put("signedIn", opening.signedIn() == null ? null : opening.signedIn().stream()
            .map(each -> Arrays.asList(each.country(), each.addresses())).toList());
        told.put("today", Arrays.asList(today.requests(), today.attacks(), today.banned(), today.door(),
            today.kernel()));
        told.put("before", opening.before() == null ? null : opening.before().stream().map(each -> List.of(
            each.second(), each.country(), each.attacks(), each.door(), each.banned())).toList());
        told.put("told", opening.told().stream().map(each -> List.of(each.at().toEpochMilli(), each.place(),
            each.country(), each.visitor(), each.method(), each.asked())).toList());
        return told;
    }

    /**
     * @param now this server's clock, whose seconds the other's are told in
     * @return what another server's plate starts from; null for an answer that is none
     */
    static WorldMapView.@Nullable Opening read(@NonNull Map<?, ?> told, @NonNull String key, @NonNull String name,
                                               @NonNull Instant now) {
        if (!(told.get("now") instanceof Number theirs)) {
            return null;
        }
        long ahead = now.getEpochSecond() - theirs.longValue();
        List<?> today = told.get("today") instanceof List<?> five && five.size() == 5 ? five
            : Collections.nCopies(5, null);
        Function<String, @Nullable List<List<?>>> listed = member -> told.get(member) instanceof List<?> ? lists(
            told.get(member), member.equals("before") ? 5 : member.equals("told") ? 6 : 2, MOST_LISTED) : null;
        List<List<?>> before = listed.apply("before");
        List<List<?>> one = listed.apply("told");
        List<List<?>> signedIn = listed.apply("signedIn");
        List<WorldMapView.Packets> packets = new ArrayList<>();
        for (String rule : WorldMapView.RULES) {
            Long read = told.get("kernelMinute") instanceof Map<?, ?> rules ? count(rules.get(rule)) : null;
            if (read != null) {
                packets.add(new WorldMapView.Packets(rule, read));
            }
        }
        String country = told.get("country") instanceof String code ? origin(code) : null;
        return new WorldMapView.Opening(new WorldMapView.Server(key, name, country, PlateState.LIVE.storageKey(),
                count(told.get("lastMinute")), packets.isEmpty() ? null : packets,
                new WorldMapView.Today(count(today.get(0)), count(today.get(1)), count(today.get(2)),
                    count(today.get(3)), count(today.get(4))), null),
            told.get("refused") instanceof List<?> refused ? refused.stream().limit(MOST_LISTED).map(TrafficWire::text)
                .filter(code -> origin(code) != null).toList() : List.of(),
            before == null ? null : before.stream().filter(each -> lately(each.get(0), ahead, now) && each.subList(2, 5)
                .stream().allMatch(counted -> count(counted) != null)).map(each ->
                new WorldMapView.Before(((Number) each.get(0)).longValue() + ahead, country(origin(text(each.get(1)))),
                    count(each.get(2)), count(each.get(3)), count(each.get(4)))).toList(),
            one == null ? List.of() : one.stream().filter(each -> each.get(0) instanceof Number).map(each ->
                new WorldMapView.Told(Instant.ofEpochMilli(((Number) each.get(0)).longValue() + ahead * 1_000),
                    text(each.get(1)), country(origin(text(each.get(2)))), text(each.get(3)), text(each.get(4)),
                    text(each.get(5)))).filter(each -> !each.place().equals(StoppedAt.BAN.storageKey())
                        || each.method().matches("\\d{1,9}")).toList(),
            signedIn == null ? null : signedIn.stream().filter(each -> origin(text(each.get(0))) != null).map(each ->
                new WorldMapView.SignedIn(text(each.get(0)), count(each.get(1)))).toList());
    }

    /** @return a country's code as facts carry it, null for the unknown one and for what is no code */
    private static @Nullable String origin(@NonNull String code) {
        return code.length() == 2 && Character.isUpperCase(code.charAt(0)) && Character.isUpperCase(code.charAt(1))
            ? code : null;
    }

    private static @NonNull String text(@Nullable Object value) {
        return !(value instanceof String text) ? "" : text.length() > MOST_TEXT ? text.substring(0, MOST_TEXT) : text;
    }

    private static @Nullable Long count(@Nullable Object value) {
        return value instanceof Number number && number.longValue() >= 0 && number.longValue() <= MOST_COUNT
            ? Long.valueOf(number.longValue()) : null;
    }

    /** @return whether a second of the other's clock is within the last minutes: no far one may move a window */
    private static boolean lately(@Nullable Object second, long ahead, @NonNull Instant now) {
        long ago = second instanceof Number number ? now.getEpochSecond() - number.longValue() - ahead : -1;
        return ago >= 0 && ago <= 900;
    }

    /** @return the counts above none of an object of counts */
    private static @NonNull Map<String, Long> counts(@Nullable Object value) {
        Map<String, Long> counts = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, count) -> {
                Long read = count(count);
                if (key instanceof String name && read != null && read > 0 && counts.size() < MOST_LISTED) {
                    counts.put(name, read);
                }
            });
        }
        return counts;
    }

    private static @NonNull List<List<?>> lists(@Nullable Object value, int size, int most) {
        List<List<?>> lists = new ArrayList<>();
        for (Object each : value instanceof List<?> all ? all : List.of()) {
            if (each instanceof List<?> list && list.size() == size && lists.size() < most) {
                lists.add(list);
            }
        }
        return lists;
    }
}
