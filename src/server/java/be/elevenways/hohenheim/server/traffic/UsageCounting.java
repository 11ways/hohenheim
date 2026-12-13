package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.runtime.StatsReading;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.traffic.common.TrafficLevel;
import be.elevenways.zenit.traffic.common.TrafficTransfer;
import be.elevenways.zenit.traffic.server.TrafficStore;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE turning of what servers and apps are doing into kept levels: a server's minute reading into its levels, its real
 * cards' bytes and every {@link #DISK_INTERVAL} its filesystems' use (the servers' store), and an app's workloads'
 * readings of one sweep into its processor and memory levels (the apps' store).
 *
 * AIDEV-NOTE: processor and network figures are counters, so each is the growth since the previous reading this sweep
 * kept: a first reading after a start of Hohenheim (or of the workload) only sets the baseline and keeps no processor
 * level. The baselines here are the minute sweep's own, never the live hub's, so a level is the exact average of the
 * minute between two sweeps however often someone watches. A counter below its baseline was reset (a reboot, a card
 * that came up again): that minute's growth is unknowable and counts nothing. An app's workloads (its releases and
 * containers) add up into ONE reading of the app per sweep, since a level averages its readings and two of one minute
 * would be read as one app at half its use. Stamped with Now when counted, as AppCounters stamps bytes.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class UsageCounting {

    /** How often a server's filesystems are kept: their use moves slowly, so a minute's reading adds nothing. */
    public static final Duration DISK_INTERVAL = Duration.ofMinutes(5);

    /** A server's previous reading of the sweep and when its filesystems were last kept. */
    private record Previous(@NonNull Instant at, HostReadings.@Nullable Counters processor,
                            @NonNull Map<String, HostReadings.Card> cards, @Nullable Instant disksAt) {
    }

    /** A workload's previous processor counters of the sweep. */
    private record Cpu(long at, double busy, double total) {
    }

    private static final Map<Integer, Previous> SERVERS = new ConcurrentHashMap<>();
    private static final Map<Integer, Cpu> WORKLOADS = new ConcurrentHashMap<>();

    private UsageCounting() {
    }

    /**
     * Counts a server's reading into its levels and its bytes, and works out what it is doing; never throws.
     *
     * @return what the server is doing, its processor and network unknown after a first reading
     */
    public static HostReadings.@NonNull Usage observe(int serverId, HostReadings.@NonNull Reading reading,
                                                      @NonNull Instant at) {
        Previous previous = SERVERS.get(serverId);
        Double cores = null;
        Double waitingDisk = reading.waitingDisk();
        HostReadings.Counters counters = reading.processor();
        if (previous != null && previous.processor() != null && counters != null && reading.cores() > 0) {
            long total = counters.total() - previous.processor().total();
            long busy = counters.busy() - previous.processor().busy();
            long waited = counters.waited() - previous.processor().waited();
            if (total > 0 && busy >= 0 && waited >= 0) {
                cores = (double) busy / total * reading.cores();
                if (waitingDisk == null) {
                    waitingDisk = (double) waited / total;
                }
            }
        }
        Long receivedPerSecond = null;
        Long sentPerSecond = null;
        long received = 0;
        long sent = 0;
        boolean measured = !reading.cards().isEmpty();
        Map<String, HostReadings.Card> cards = new HashMap<>();
        for (HostReadings.Card card : reading.cards()) {
            cards.put(card.name(), card);
            HostReadings.Card before = previous == null ? null : previous.cards().get(card.name());
            if (before != null && card.receivedBytes() >= before.receivedBytes()
                && card.sentBytes() >= before.sentBytes()) {
                received += card.receivedBytes() - before.receivedBytes();
                sent += card.sentBytes() - before.sentBytes();
            } else {
                measured = false;
            }
        }
        if (measured && previous != null && previous.cards().keySet().equals(cards.keySet())) {
            long seconds = Duration.between(previous.at(), at).toSeconds();
            if (seconds > 0) {
                receivedPerSecond = received / seconds;
                sentPerSecond = sent / seconds;
            }
        }
        boolean disksDue = previous == null || previous.disksAt() == null
            || !at.isBefore(previous.disksAt().plus(DISK_INTERVAL).minusSeconds(30));
        SERVERS.put(serverId, new Previous(at, counters, cards, disksDue ? at
            : previous.disksAt()));

        HohenheimTraffic.Counted servers = HohenheimTraffic.Counted.SERVERS;
        String source = HohenheimTraffic.serverSource(serverId);
        level(servers, source, UsageLevel.PROCESSOR, cores, at);
        level(servers, source, UsageLevel.LOAD, reading.load(), at);
        level(servers, source, UsageLevel.WAITING_DISK, waitingDisk, at);
        level(servers, source, UsageLevel.WAITING_MEMORY, reading.waitingMemory(), at);
        level(servers, source, UsageLevel.MEMORY_USED, (double) reading.usedBytes(), at);
        level(servers, source, UsageLevel.MEMORY_CACHE, (double) reading.cacheBytes(), at);
        level(servers, source, UsageLevel.SWAP_USED, (double) reading.memory().swapUsedBytes(), at);
        HostReadings.Sensor sensor = reading.processorSensor();
        level(servers, source, UsageLevel.TEMPERATURE, sensor == null ? null : sensor.celsius(), at);
        if (receivedPerSecond != null) {
            TrafficStore store = HohenheimTraffic.store(servers);
            if (store != null) {
                store.record(new TrafficTransfer(at, source, sent, received));
            }
        }
        if (disksDue) {
            for (HostReadings.Filesystem filesystem : reading.filesystems()) {
                String disk = HohenheimTraffic.diskSource(serverId, filesystem.mount());
                level(servers, disk, UsageLevel.DISK_USED, (double) filesystem.usedBytes(), at);
                level(servers, disk, UsageLevel.DISK_SIZE, (double) filesystem.sizeBytes(), at);
            }
        }
        Long uptime = reading.uptimeSeconds();
        return new HostReadings.Usage(cores, reading.cores(), reading.load(), waitingDisk, reading.waitingMemory(),
            reading.memory().totalBytes(), reading.usedBytes(), reading.availableBytes(), reading.cacheBytes(),
            reading.memory().swapTotalBytes(), reading.memory().swapUsedBytes(), receivedPerSecond, sentPerSecond,
            uptime == null ? null : at.minusSeconds(uptime), sensor == null ? null : sensor.celsius(),
            sensor == null ? null : sensor.highest(), sensor == null ? null : sensor.critical(),
            reading.filesystems(), reading.btrfs(), at);
    }

    /**
     * @return the cores the workload used on average since its previous reading of the sweep, null for a first one
     *         or a driver that reads it no processor counters
     */
    public static @Nullable Double coresOf(int workloadId, @NonNull StatsReading reading) {
        StatsReading.CpuCounters cpu = reading.cpu();
        if (cpu == null) {
            WORKLOADS.remove(workloadId);
            return null;
        }
        Cpu previous = WORKLOADS.put(workloadId, new Cpu(reading.at(), cpu.busy(), cpu.total()));
        if (previous == null || reading.at() <= previous.at()) {
            return null;
        }
        double total = cpu.total() - previous.total();
        double busy = cpu.busy() - previous.busy();
        return total > 0 && busy >= 0 ? busy / total * Math.max(1, reading.cores()) : null;
    }

    /**
     * One sweep's readings of the apps, each workload's under its owner app, counted as ONE reading per app.
     *
     * AIDEV-NOTE: a processor sum missing a workload (a first reading is only a baseline, a read that failed has
     * none) would be kept as the app's truth, too low; such an app keeps no processor level this minute, only its
     * memory. Memory is what the workloads that answered hold.
     */
    public static final class AppSweep {

        private final Map<Integer, Double> cores = new HashMap<>();
        private final Map<Integer, Long> memory = new HashMap<>();
        private final Set<Integer> partial = new HashSet<>();

        /**
         * Adds one workload of the app.
         *
         * @param cores       what it used since its previous reading, null when that is not known this minute
         * @param memoryBytes its memory, null when it could not be read
         */
        public void workload(int appId, @Nullable Double cores, @Nullable Long memoryBytes) {
            if (cores == null) {
                this.partial.add(appId);
            } else {
                this.cores.merge(appId, cores, Double::sum);
            }
            if (memoryBytes != null) {
                this.memory.merge(appId, memoryBytes, Long::sum);
            }
        }

        /** Keeps each app read this sweep: its memory, and its processor when every workload of it said one. */
        public void count(@NonNull Instant at) {
            this.memory.forEach((appId, bytes) -> {
                String source = HohenheimTraffic.appSource(appId);
                Double used = this.partial.contains(appId) ? null : this.cores.get(appId);
                level(HohenheimTraffic.Counted.APPS, source, UsageLevel.PROCESSOR, used, at);
                level(HohenheimTraffic.Counted.APPS, source, UsageLevel.MEMORY_USED, (double) bytes, at);
            });
        }
    }

    /** Forgets every workload outside {@code running} and every server outside {@code read}. */
    public static void retain(@NonNull Set<Integer> running, @NonNull Set<Integer> read) {
        WORKLOADS.keySet().retainAll(running);
        SERVERS.keySet().retainAll(read);
    }

    private static void level(HohenheimTraffic.@NonNull Counted counted, @NonNull String source,
                              @NonNull UsageLevel level, @Nullable Double value, @NonNull Instant at) {
        if (value == null || !Double.isFinite(value)) {
            return;
        }
        // Between the stop step and the next start nothing counts; the process is ending.
        TrafficStore store = HohenheimTraffic.store(counted);
        if (store == null) {
            Blast.slog("traffic.level_not_counted", Map.of("source", source, "level", level.storageKey()));
            return;
        }
        store.record(new TrafficLevel(at, source, level.storageKey(), value));
    }
}
