package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.hohenheim.traffic.map.StoppedAt;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.common.TrafficHit;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficReader;
import be.elevenways.zenit.traffic.server.TrafficStore;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * THE account of whom and what this server stopped: attacks at its sites, failed logins, addresses it banned, what the
 * proxy refused of banned ones and the packets its kernel dropped, each told to the live pictures as it happens and
 * counted by country and minute.
 *
 * AIDEV-NOTE: counted in traffic files of its own ({@link HohenheimTraffic.Counted#STOPPED}), never in the web's
 * totals: none but the first is a request a site answered. A source there is a {@link StoppedAt} and a country
 * ({@code ssh/PK}, {@code ??} for an unknown one); the kernel's is told by rule ({@code kernel/listed}) with the
 * packets as its bytes, so a reading of nothing is a hit of no bytes and tells "none" from "not read". Telling never
 * fails what it tells of.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StoppedVisitors {

    /** The kernel's rules, as the sources name them. */
    public static final String LISTED = WorldMapView.RULES.get(0);
    public static final String COUNTRIES = WorldMapView.RULES.get(1);
    public static final String BANNED = WorldMapView.RULES.get(2);

    /** Packets read since the live pictures were last told, by rule; a rule not read since is not there. */
    private static final Map<String, Long> UNTOLD_PACKETS = new TreeMap<>();

    /** How long what was stopped is remembered one by one, and how much of it at most. */
    private static final Duration REMEMBERED = Duration.ofMinutes(10);
    private static final int MOST_REMEMBERED = 2_000;

    /** What was stopped lately, oldest first: in memory alone, for a map opened in the middle of an attack. */
    private static final Deque<WorldMapView.Told> LATELY = new ArrayDeque<>();

    private StoppedVisitors() {
    }

    /** An attack a site answered; the request itself is what the live pictures show of it. */
    public static void atSite(@NonNull String ip, @NonNull String method, @NonNull String path) {
        tell(StoppedAt.SITE, ip, method, path);
    }

    /** A login that failed at SSH or SFTP, once for each connection. */
    public static void atSsh(@NonNull String ip, boolean unknownName) {
        tell(StoppedAt.SSH, ip, "", unknownName ? StoppedAt.UNKNOWN_NAME : StoppedAt.SIGN_IN);
    }

    /** What the proxy refused of an address banned before; nothing was asked where only its connection was closed. */
    public static void atDoor(@NonNull String ip, @NonNull String method, @NonNull String path) {
        tell(StoppedAt.DOOR, ip, method, path);
    }

    /** An address this server banned over what it saw itself. */
    public static void banned(@NonNull String ip, @NonNull String reason, @NonNull Duration length) {
        tell(StoppedAt.BAN, ip, String.valueOf(Math.max(1, length.toHours())), reason);
    }

    /** Packets a rule of the kernel dropped since it was last read, none included. */
    public static void inKernel(@NonNull String rule, long packets) {
        synchronized (UNTOLD_PACKETS) {
            UNTOLD_PACKETS.merge(rule, packets, Long::sum);
        }
        count(hit(StoppedAt.KERNEL.storageKey() + '/' + rule, "", "", rule, packets, HitFacts.NONE));
    }

    /** Tells the live pictures what each rule dropped since they were last told, once a minute; nothing unread. */
    public static void tellKernel() {
        Map<String, Long> read;
        synchronized (UNTOLD_PACKETS) {
            read = Map.copyOf(UNTOLD_PACKETS);
            UNTOLD_PACKETS.clear();
        }
        read.forEach((rule, packets) -> HohenheimTraffic.live()
            .offer(hit(StoppedAt.KERNEL.storageKey() + '/' + rule, "", "", "", packets, HitFacts.NONE)));
    }

    /** @return what was stopped in the last ten minutes, one by one, oldest first; none of before the last start */
    public static @NonNull List<WorldMapView.Told> lately() {
        synchronized (LATELY) {
            forgetOld();
            return List.copyOf(LATELY);
        }
    }

    private static void forgetOld() {
        Instant oldest = Now.instant().minus(REMEMBERED);
        while (!LATELY.isEmpty() && (LATELY.size() > MOST_REMEMBERED || LATELY.getFirst().at().isBefore(oldest))) {
            LATELY.removeFirst();
        }
    }

    private static void tell(@NonNull StoppedAt place, @NonNull String ip, @NonNull String method,
                             @NonNull String path) {
        try {
            String country = VisitorCountries.INSTANCE.of(ip);
            HitFacts facts = new HitFacts(country, Objects.requireNonNull(place.verdict()).storageKey());
            count(hit(place.storageKey() + '/' + (country == null ? WorldMapView.Place.UNKNOWN : country), ip, method,
                path, 0, facts));
            synchronized (LATELY) {
                LATELY.addLast(new WorldMapView.Told(Now.instant(), place.storageKey(),
                    country == null ? WorldMapView.Place.UNKNOWN : country, ip, method, path));
                forgetOld();
            }
            if (place.live()) {
                boolean ban = place == StoppedAt.BAN;
                HohenheimTraffic.live().offer(hit(place.storageKey(),
                    ban ? new StoppedAt.Banned(ip, path).spelled() : ip, method, ban ? "" : path, 0, facts));
            }
        } catch (RuntimeException untold) {
            Blast.log("STOPPED: what was stopped at", place.storageKey(), "was not counted -", untold.getMessage());
        }
    }

    private static @NonNull TrafficHit hit(@NonNull String source, @NonNull String ip, @NonNull String method,
                                           @NonNull String path, long packets, @NonNull HitFacts facts) {
        return new TrafficHit(Now.instant(), source, "", path, method, 403, packets, 0, 0, ip, null, null, facts);
    }

    private static void count(@NonNull TrafficHit hit) {
        HohenheimTraffic.count(HohenheimTraffic.Counted.STOPPED, hit);
    }

    /**
     * What was stopped in a period.
     *
     * @param byCountry how often at each place, by country's code
     * @param packets   the packets by kernel rule; a rule that was not read then is not there
     */
    public record Stopped(@NonNull Map<StoppedAt, Map<String, Long>> byCountry, @NonNull Map<String, Long> packets) {

        public long at(@NonNull StoppedAt place) {
            return this.byCountry.getOrDefault(place, Map.of()).values().stream().mapToLong(Long::longValue).sum();
        }

        /** @return the packets of every rule, null when none was read */
        public @Nullable Long allPackets() {
            return this.packets.isEmpty() ? null
                : Long.valueOf(this.packets.values().stream().mapToLong(Long::longValue).sum());
        }
    }

    /** @return what was stopped in the period, null when nothing is counted now or a day of it cannot be read */
    public static @Nullable Stopped between(@NonNull Instant from, @NonNull Instant to,
                                            @NonNull TrafficGranularity granularity) {
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.STOPPED);
        if (store == null) {
            return null;
        }
        Map<StoppedAt, Map<String, Long>> byCountry = new HashMap<>();
        Map<String, Long> packets = new HashMap<>();
        TrafficReader.Report<Map<String, TrafficTotals>> read = store.reader()
            .collected(new TrafficQuery(Set.of(), from, to, granularity), false).totalsBySourceReport();
        if (!read.coverage().periodsComplete()) {
            return null;
        }
        read.data().forEach((source, totals) -> {
            int slash = source.indexOf('/');
            String what = source.substring(slash + 1);
            for (StoppedAt place : StoppedAt.values()) {
                if (slash < 0 || !source.substring(0, slash).equals(place.storageKey())) {
                    continue;
                }
                if (place == StoppedAt.KERNEL) {
                    packets.put(what, totals.bytesSent());
                } else {
                    byCountry.computeIfAbsent(place, any -> new HashMap<>()).put(what, totals.requests());
                }
            }
        });
        return new Stopped(byCountry, packets);
    }
}
