package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.HohenheimStatsFunctions.Metric;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostReadingsFeed;
import be.elevenways.hohenheim.server.runtime.StatsFeed;
import be.elevenways.hohenheim.server.runtime.StatsReading;
import be.elevenways.hohenheim.server.runtime.StatsStreamSupport;
import be.elevenways.hohenheim.server.traffic.AppCounters;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.RecentSamples;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * THE live-stats consumer of the streaming seam: one stream per OBSERVED app or server, decoded into typed samples,
 * fanned out to every viewer and torn down the moment the last one leaves.
 *
 * Bounded by construction, which is the whole reason a hub exists instead of a stream per
 * viewer: ONE stream per app or server no matter how many tabs are open, a ring of
 * {@link #HISTORY} samples and nothing else retained. This is live OBSERVATION -- there is
 * deliberately no metrics store, no rollup and no disk anywhere in this class; each app reading's network counters go
 * on to AppCounters, whose app totals are the store that remembers them, and what is kept of a server and an app is
 * the minute sweep's (ObserveInstanceMemory).
 *
 * AIDEV-NOTE: the ring is what makes a RECONNECT bounded too. A viewer that drops and
 * comes back replays at most HISTORY samples and then follows live; it never asks the
 * daemon to re-send anything, because the daemon cannot.
 * AIDEV-NOTE: an app's stream is its driver's stats lane; a server's is its own kernel read every
 * {@link HostReadingsFeed#INTERVAL} through its shell (HostReadingsFeed), the same readings the minute sweep takes,
 * decoded by the same Decoder into the same samples, so a page draws a server and an app alike.
 */
public final class InstanceStats {

    /** Samples kept per app or server, a new link's replay; docker emits roughly one per second. */
    public static final int HISTORY = HohenheimStatsFunctions.WINDOW;

    /** The sessions by their key: an app's workload ({@link #appKey}) or a server ({@link #serverKey}). */
    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();

    private InstanceStats() {
    }

    /**
     * One decoded sample.
     *
     * @param cpuPercent   CPU use across all cores, 0..(100 * cores); 0 when {@code cpuReported} is false
     * @param memoryBytes  current working set
     * @param memoryLimit  the cgroup limit, or 0 when the daemon reports none
     * @param rxBytes      cumulative received bytes across every interface
     * @param txBytes      cumulative transmitted bytes
     * @param cores        the CPUs the daemon reports online for it, what {@code cpuPercent} is a share of (100 each)
     * @param cpuReported  false when the runtime gives this workload no CPU reading at all (a VM without its agent)
     */
    public record Sample(long at, double cpuPercent, long memoryBytes, long memoryLimit,
                         long rxBytes, long txBytes, int cores, boolean cpuReported) {

        /** A sample whose CPU figure the runtime reported. */
        public Sample(long at, double cpuPercent, long memoryBytes, long memoryLimit, long rxBytes, long txBytes,
                      int cores) {
            this(at, cpuPercent, memoryBytes, memoryLimit, rxBytes, txBytes, cores, true);
        }

        /** The wire shape both the channel and the page render from; metric keys come
         * from the one vocabulary the browser folds them back out with. An unreported CPU
         * carries no CPU figure, only the flag that says so. */
        public @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put(HohenheimStatsFunctions.AT_KEY, this.at);
            if (this.cpuReported) {
                map.put(Metric.CPU.key(), this.cpuPercent);
            } else {
                map.put(HohenheimStatsFunctions.CPU_UNREPORTED_KEY, true);
            }
            map.put(Metric.MEMORY.key(), this.memoryBytes);
            map.put(HohenheimStatsFunctions.MEMORY_LIMIT_KEY, this.memoryLimit);
            map.put(Metric.RX.key(), this.rxBytes);
            map.put(Metric.TX.key(), this.txBytes);
            map.put(HohenheimStatsFunctions.CORES_KEY, this.cores);
            return map;
        }
    }

    /**
     * One follower of a stream: every sample, and word when its figures stop being read.
     *
     * AIDEV-NOTE: a missed read (the stream goes on) and the stream's end both say {@link #unread}: whatever the
     * viewer was sent last is no longer now, and a page says "No reading" until a sample arrives again.
     */
    @FunctionalInterface
    public interface Viewer extends Consumer<Sample> {

        /** The figures stopped being read at {@code at}: a read missed, or the stream ended. */
        default void unread(long at) {
        }

        /** @return a viewer handing each sample and each stop on as the wire frame a page folds */
        static @NonNull Viewer ofFrames(@NonNull Consumer<Map<String, Object>> frames) {
            return new Viewer() {
                @Override
                public void accept(@NonNull Sample sample) {
                    frames.accept(sample.toMap());
                }

                @Override
                public void unread(long at) {
                    Map<String, Object> frame = new LinkedHashMap<>();
                    frame.put(HohenheimStatsFunctions.AT_KEY, at);
                    frame.put(HohenheimStatsFunctions.UNREAD_KEY, true);
                    frames.accept(frame);
                }
            };
        }
    }

    /**
     * Attach a viewer, replaying the ring first so a freshly opened tab has a chart
     * immediately rather than a minute of blankness.
     *
     * @return a handle whose {@code close()} detaches it (and tears the stream down when it
     *         was the last viewer)
     * @throws IOException when the workload has no stats to follow (absent, stopped, an
     *                     application nothing serves, or a driver without a streaming lane)
     */
    public static @NonNull Subscription subscribe(int instanceId, @NonNull Viewer viewer)
            throws IOException {
        // An application's samples are its serving release's: the ring the overview and the Metrics tab seed from.
        Integer workloadId = ApplicationReleases.workloadIdOf(instanceId);
        if (workloadId == null) {
            throw new IOException("Nothing serves application " + instanceId + " yet");
        }
        return attach(appKey(workloadId), () -> openApp(workloadId), viewer);
    }

    /**
     * Attach a viewer of a server's own kernel, replaying its ring first, as {@link #subscribe} does an app's.
     *
     * @throws IOException when the server is gone or its kernel cannot be read (HostReadings.measurable)
     */
    public static @NonNull Subscription subscribeServer(int serverId, @NonNull Viewer viewer)
            throws IOException {
        return attach(serverKey(serverId), () -> openServer(serverId), viewer);
    }

    /** Detach handle; closing twice is a no-op. */
    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    /** The samples currently held for an instance, oldest first; empty when nobody watches. */
    public static @NonNull List<Sample> history(int instanceId) {
        return historyOf(appKey(instanceId));
    }

    /** @return how many viewers follow the instance's stream right now; a released link is no viewer */
    public static int viewers(int instanceId) {
        Session session = SESSIONS.get(appKey(instanceId));
        return session == null ? 0 : session.viewers.size();
    }

    /** @return how many viewers follow the server's stream right now */
    public static int serverViewers(int serverId) {
        Session session = SESSIONS.get(serverKey(serverId));
        return session == null ? 0 : session.viewers.size();
    }

    /**
     * The most recent working set (MB) of an instance, or null when this hub holds no
     * sample for it.
     *
     * AIDEV-NOTE: deliberately NEVER opens a stream. A live figure exists exactly while
     * somebody watches the workload, and a REST read that started a daemon stats stream
     * per workload would turn one host listing into N daemon streams for one number.
     * Absent is an honest answer here; an invented one is not.
     */
    public static @Nullable Long lastMemoryMb(int instanceId) {
        List<Sample> samples = history(instanceId);
        if (samples.isEmpty()) {
            return null;
        }
        return samples.get(samples.size() - 1).memoryBytes() / ByteUnit.MEGABYTE.factor();
    }

    /** Close every live stream; ServerMain's shutdown step and the tests' cleanup hook. */
    public static void shutdown() {
        for (Session session : SESSIONS.values()) {
            session.end();
        }
        SESSIONS.clear();
    }

    private static @NonNull String appKey(int workloadId) {
        return "app:" + workloadId;
    }

    private static @NonNull String serverKey(int serverId) {
        return "server:" + serverId;
    }

    private static @NonNull List<Sample> historyOf(@NonNull String key) {
        Session session = SESSIONS.get(key);
        return session == null ? List.of() : session.history();
    }

    /**
     * AIDEV-NOTE: a session that ended (its last viewer left, its stream failed or ran out) never starts again; it
     * leaves the map as it ends, and the next viewer makes a fresh one. Joining and leaving are decided under the
     * session's own lock, so a last leave and a join never leave two streams for one key or a viewer on a dead one.
     */
    private static @NonNull Subscription attach(@NonNull String key, @NonNull Opener opener,
                                                @NonNull Viewer viewer) throws IOException {
        while (true) {
            Session session = SESSIONS.computeIfAbsent(key, id -> new Session(id, opener));
            if (session.join(viewer)) {
                return () -> session.leave(viewer);
            }
            SESSIONS.remove(key, session);
        }
    }

    /** An app's stream: its driver's stats lane, each reading also feeding the app's traffic totals. */
    private static @NonNull Opened openApp(int workloadId) throws IOException {
        InstanceService.Resolved resolved = new InstanceService().resolve(workloadId);
        int appId = ApplicationReleases.linkOwnerOf(resolved.row());
        if (!(resolved.runtime() instanceof StatsStreamSupport support)) {
            throw new IOException("The driver of instance " + workloadId + " has no live-stats lane");
        }
        // The same reading feeds the app's traffic totals, on the one baseline the memory sweep reads too.
        return new Opened(support.openStats(resolved.spec().handle()),
            reading -> AppCounters.observe(appId, workloadId, reading));
    }

    /** A server's stream: its own kernel through its shell; what is kept of it is the minute sweep's alone. */
    private static @NonNull Opened openServer(int serverId) throws IOException {
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostReadings.measurable(server)) {
            throw new IOException("Server " + serverId + " has no kernel to read");
        }
        return new Opened(new HostReadingsFeed(server), reading -> { });
    }

    /** Opens one subject's stream; called once per session start. */
    @FunctionalInterface
    private interface Opener {
        @NonNull Opened open() throws IOException;
    }

    /** A subject's opened stream and what each of its readings goes on to besides the viewers. */
    private record Opened(@NonNull StatsFeed feed, @NonNull Consumer<StatsReading> observed) {
    }

    // -- one app's or server's stream -------------------------------------------

    private static final class Session {

        private final String key;
        private final Opener opener;
        private final List<Viewer> viewers = new CopyOnWriteArrayList<>();
        private final RecentSamples<Sample> ring = new RecentSamples<>(HISTORY);

        private @Nullable StatsFeed stream;
        private @NonNull Consumer<StatsReading> observed = reading -> { };
        private @Nullable JobRunner pumps;
        private boolean started;
        private boolean ended;
        /** When the last read missed, 0 while the newest thing read is a sample. */
        private long unreadAt;

        Session(@NonNull String key, @NonNull Opener opener) {
            this.key = key;
            this.opener = opener;
        }

        /**
         * Starts the stream on the first join, replays the ring (and a missed read after it) to the viewer and adds
         * it, in one step under the session's lock, the lock the pump records under: a sample read meanwhile waits
         * for the replay, then reaches the viewer live, never in neither.
         *
         * @return false when the session already ended, for the caller to make a fresh one
         * @throws IOException when the stream cannot be opened; the session then ends
         */
        synchronized boolean join(@NonNull Viewer viewer) throws IOException {
            if (this.ended) {
                return false;
            }
            if (!this.started) {
                Opened opened;
                try {
                    opened = this.opener.open();
                } catch (IOException | RuntimeException unopened) {
                    this.end();
                    throw unopened;
                }
                this.stream = opened.feed();
                this.observed = opened.observed();
                this.started = true;
                // AIDEV-NOTE: the pump reads a daemon socket, a pipe or a shell (a platform thread) and serves every
                // viewer, so its runner is DETACHED from the viewer whose subscribe started it; the stream's close is
                // what ends its read.
                JobRunner runner = JobRunner.create("hohenheim-stats-" + this.key.replace(':', '-'),
                    JobRunner.CallerContext.DETACHED);
                this.pumps = runner;
                runner.startBlockingThread(this::pump);
            }
            for (Sample sample : this.ring.list()) {
                viewer.accept(sample);
            }
            if (this.unreadAt > 0) {
                viewer.unread(this.unreadAt);
            }
            this.viewers.add(viewer);
            return true;
        }

        /** Detaches a viewer; the last one ends the session, its stream a real socket and a real sampling cost. */
        synchronized void leave(@NonNull Viewer viewer) {
            if (this.viewers.remove(viewer) && this.viewers.isEmpty()) {
                this.end();
            }
        }

        /** Ends the session for good: out of the map, its stream closed and its pump released. */
        synchronized void end() {
            this.ended = true;
            SESSIONS.remove(this.key, this);
            StatsFeed stream = this.stream;
            this.stream = null;
            if (stream != null) {
                stream.close();
            }
            JobRunner runner = this.pumps;
            this.pumps = null;
            if (runner != null) {
                runner.shutdown();
            }
        }

        synchronized @NonNull List<Sample> history() {
            return this.ring.list();
        }

        /** Records a sample in the ring and names the viewers it reaches; one attached after this finds it there. */
        private synchronized @NonNull List<Viewer> record(@NonNull Sample sample) {
            this.ring.add(sample);
            this.unreadAt = 0;
            return List.copyOf(this.viewers);
        }

        /** Records a missed read and names the viewers to tell; one attached after this is told on its replay. */
        private synchronized @NonNull List<Viewer> missed(long at) {
            this.unreadAt = at;
            return List.copyOf(this.viewers);
        }

        /** Ends the session after its stream did and names the viewers to tell, none when it had ended already. */
        private synchronized @NonNull List<Viewer> finish() {
            if (this.ended) {
                return List.of();
            }
            List<Viewer> left = List.copyOf(this.viewers);
            this.end();
            return left;
        }

        /**
         * Turn the stream's readings into samples and fan each out to every viewer; a missed read is said to them
         * and the stream read on, and however the stream ends (run out, closed, or a failure) the session ends with
         * it and its viewers are told.
         */
        private void pump() {
            Decoder decoder = new Decoder();
            StatsFeed stream;
            synchronized (this) {
                stream = this.stream;
            }
            try {
                while (stream != null) {
                    StatsReading reading;
                    try {
                        reading = stream.next();
                    } catch (StatsFeed.MissedReading missed) {
                        long at = Now.millis();
                        for (Viewer viewer : this.missed(at)) {
                            this.tell(viewer, () -> viewer.unread(at));
                        }
                        continue;
                    }
                    if (reading == null) {
                        break;
                    }
                    Sample sample = decoder.next(reading);
                    this.observed.accept(reading);
                    for (Viewer viewer : this.record(sample)) {
                        this.tell(viewer, () -> viewer.accept(sample));
                    }
                }
            } catch (RuntimeException failure) {
                Blast.log("STATS: the stream of", this.key, "failed:", failure.getMessage());
            } finally {
                long at = Now.millis();
                for (Viewer viewer : this.finish()) {
                    this.tell(viewer, () -> viewer.unread(at));
                }
            }
        }

        /** Hands a viewer one thing; a viewer that throws is logged and the others still hear it. */
        private void tell(@NonNull Viewer viewer, @NonNull Runnable told) {
            try {
                told.run();
            } catch (RuntimeException viewerFailure) {
                Blast.log("STATS: viewer of", this.key, "threw:", viewerFailure.getMessage());
            }
        }
    }

    /**
     * Consecutive readings into samples. CPU is a DELTA between readings (every driver reports cumulative counters),
     * so the very first observation legitimately yields no CPU figure and is reported as zero rather than as a spike.
     *
     * AIDEV-NOTE: a reading whose counters have not moved since the last measured one (an Incus VM's metrics refresh
     * about every 8 seconds, slower than they are read) keeps the last measured window's share: that window is still
     * the newest measurement, and a zero would be a dip that never happened.
     */
    static final class Decoder {

        private @Nullable StatsReading base;
        private double share;

        @NonNull Sample next(@NonNull StatsReading reading) {
            StatsReading.CpuCounters cpu = reading.cpu();
            if (cpu == null) {
                return sampleOf(reading, 0, false);
            }
            StatsReading.CpuCounters previous = this.base == null ? null : this.base.cpu();
            if (previous == null) {
                this.base = reading;
            } else if (cpu.total() - previous.total() > 0) {
                double busy = cpu.busy() - previous.busy();
                this.share = busy > 0 ? busy / (cpu.total() - previous.total()) * reading.cores() * 100.0 : 0;
                this.base = reading;
            }
            return sampleOf(reading, this.share, true);
        }

        private static @NonNull Sample sampleOf(@NonNull StatsReading reading, double cpu, boolean reported) {
            return new Sample(reading.at(), cpu, reading.memoryBytes(), reading.memoryLimit(), reading.rxBytes(),
                reading.txBytes(), reading.cores(), reported);
        }
    }
}
