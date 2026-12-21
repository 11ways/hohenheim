package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.MemoryPressureSupport;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.SystemPurpose;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.IntFunction;

/**
 * Restarts a running workload a site serves once it is down while its process lives, which its container never reports:
 * it keeps accepting connections without answering HTTP, or it keeps failing while it is stuck waiting for memory.
 *
 * AIDEV-NOTE: Taverne Tomberg's Node app hung on a dead MongoDB connection on 2026-10-30 and served nothing for hours
 * while its container ran and every status read said running; only a hand restart brought it back. The evidence is
 * deliberately narrow: a connect that is REFUSED is no evidence (a crashed listener ends its container, which the
 * status reconciler handles, and a host the probe cannot reach refuses every connect), a probe lane that could not
 * run is no evidence, and any HTTP answer, a 500 included, means the process answers. Only "connects, then says
 * nothing within the probe's 5 seconds" for {@link #MISSES_BEFORE_RESTART} sweeps in a row counts, and an app that
 * keeps hanging after its restarts is left alone ({@link #RESTARTS_BEFORE_GIVING_UP}) with a crash-loop alert, since
 * a restart is evidently no cure. The counts are per controller process and keyed by controller scope: a controller
 * restart starts them over, which only delays a restart.
 *
 * AIDEV-NOTE: diax (WordPress, 256 MB, up to 150 Apache workers) thrashed inside its memory limit for 37 minutes on
 * 2026-12-21 and nothing restarted it: any answer, a quick 500 or one lucky 200, starts that count over. So a failed
 * answer (none in time, or a 5xx) also counts while the kernel says all of the app's work stands still waiting for
 * memory ({@link #STARVED_SHARE}), and an answer in between does not erase it ({@link #STARVED_SWEEPS}). Neither half
 * is evidence alone: a 500 without the pressure is the app's own bug, which no restart cures, and a busy app under
 * pressure that answers in time serves. A pressure that could not be read is no evidence.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HungWorkloads {

    /** Sweeps in a row a workload may connect without answering before it is restarted. */
    static final int MISSES_BEFORE_RESTART = 3;

    /** Restarts within {@link #RESTART_WINDOW} after which a still-hanging workload is left alone. */
    static final int RESTARTS_BEFORE_GIVING_UP = 3;

    /**
     * Restarts within {@link #RESTART_WINDOW} after which a workload stuck waiting for memory is left alone: one that
     * fills its memory again so soon has too little of it or too much work, which no second restart changes.
     */
    static final int STARVED_RESTARTS_BEFORE_GIVING_UP = 1;

    /** The window {@link #RESTARTS_BEFORE_GIVING_UP} and {@link #STARVED_RESTARTS_BEFORE_GIVING_UP} count in. */
    static final Duration RESTART_WINDOW = Duration.ofHours(1);

    /**
     * The share of the last minute in which all of a workload's work stood still waiting for memory (its cgroup's
     * {@code memory.pressure}, full avg60) from which its failed answers are its memory's doing.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-22, 100 to 150 processes in a 128 MB container: answers in 0.3 to 0.7
     * seconds at 15 to 29%, no answer within 5 seconds at 58 to 60%.
     */
    static final double STARVED_SHARE = 0.4;

    /** The last sweeps a workload stuck waiting for memory is judged over: about ten minutes. */
    static final int STARVED_SWEEPS = 5;

    /** How many of the last {@link #STARVED_SWEEPS}, the latest included, must have found it failing and stuck. */
    static final int STARVED_BEFORE_RESTART = 3;

    /** The path every probe asks: what the site's root request reaches. */
    private static final String PROBE_PATH = "/";

    private record Target(int server, int port, @NonNull Instant started) {}

    /**
     * What one request to a workload found.
     *
     * @param status  the status code of its answer, 0 when it took the request and gave none in time, null when nothing
     *                was established: refused, or the probe could not run
     * @param stalled for a failed answer, the share of the last minute in which all its work stood still waiting for
     *                memory; null when not known or not asked
     */
    private record Look(@Nullable Integer status, @Nullable Double stalled) {

        boolean silent() {
            return this.status != null && this.status == 0;
        }

        /** Only a failed answer has its pressure read, so this says both. */
        boolean starved() {
            return this.stalled != null && this.stalled >= STARVED_SHARE;
        }

        /** @return how many restarts within {@link #RESTART_WINDOW} its workload is given */
        int restarts() {
            return this.starved() ? STARVED_RESTARTS_BEFORE_GIVING_UP : RESTARTS_BEFORE_GIVING_UP;
        }

        /** @return what was seen, for a look that is silent or starved */
        @NonNull Microcopy seen() {
            if (!this.starved()) {
                return HohenheimMicrocopy.VIOLATIONS.of("workload_no_http_answer")
                    .withArg("seconds", PublishedPortProbe.HTTP_WAIT.toSeconds());
            }
            Percent stood = Percent.of(Math.round(this.stalled * 100));
            return this.silent()
                ? HohenheimMicrocopy.VIOLATIONS.of("workload_starved_silent").withArg("stalled", stood)
                    .withArg("seconds", PublishedPortProbe.HTTP_WAIT.toSeconds())
                : HohenheimMicrocopy.VIOLATIONS.of("workload_starved_error").withArg("stalled", stood)
                    .withArg("status", this.status);
        }
    }

    /**
     * What the last sweeps found of one running workload.
     *
     * @param misses  the sweeps in a row it gave no answer in
     * @param starved of the last {@link #STARVED_SWEEPS}, oldest first, whether each found it failing and stuck
     */
    private record Streak(@NonNull Target target, int misses, @NonNull List<Boolean> starved) {

        @NonNull Streak after(@NonNull Look look) {
            List<Boolean> last = new ArrayList<>(this.starved);
            last.add(look.starved());
            return new Streak(this.target, look.silent() ? this.misses + 1 : 0,
                List.copyOf(last.subList(Math.max(0, last.size() - STARVED_SWEEPS), last.size())));
        }

        /** Whether it says nothing against the workload. */
        boolean clear() {
            return this.misses == 0 && !this.starved.contains(true);
        }

        boolean hung() {
            return this.misses >= MISSES_BEFORE_RESTART;
        }

        boolean starving() {
            return this.starved.getLast()
                && this.starved.stream().filter(Boolean::booleanValue).count() >= STARVED_BEFORE_RESTART;
        }
    }

    private static final Map<String, Streak> STREAKS = new ConcurrentHashMap<>();

    private static final Map<String, Deque<Instant>> RESTARTS = new ConcurrentHashMap<>();

    /** The last restart of each workload that was told not to have cured it, so each is told once. */
    private static final Map<String, Instant> TOLD = new ConcurrentHashMap<>();

    private final @NonNull InstanceService instances;
    private final @NonNull IntFunction<PublishedPortProbe> probes;
    private final @NonNull Executor queue;

    public HungWorkloads() {
        this(new InstanceService(), PublishedPortProbe::forHost, HandlerSupport::inBackground);
    }

    /**
     * @param probes  the probe lane of a host, by server id
     * @param queue background lane carrying the caller's datasource and identity
     */
    public HungWorkloads(@NonNull InstanceService instances, @NonNull IntFunction<PublishedPortProbe> probes,
                         @NonNull Executor queue) {
        this.instances = instances;
        this.probes = probes;
        this.queue = queue;
    }

    /** @return the ids queued for a final check, not a claim that any restart succeeded */
    public @NonNull List<Integer> sweep() {
        Map<Integer, Integer> served = servedWorkloads();
        Set<String> keys = new HashSet<>();
        served.keySet().forEach(id -> keys.add(key(id)));
        STREAKS.keySet().retainAll(keys);
        List<Integer> queued = new ArrayList<>();
        served.forEach((instanceId, port) -> {
            try {
                if (check(instanceId, port)) {
                    queued.add(instanceId);
                }
            } catch (RuntimeException failed) {
                STREAKS.remove(key(instanceId));
                // One record must never end the sweep for the rest.
                Blast.log("HUNG WORKLOADS: could not check instance", instanceId, "-", failed.getMessage());
            }
        });
        return queued;
    }

    /**
     * Every workload an enabled instance site with a routable domain forwards plain HTTP to, with the port the proxy
     * dials: the proxy's own resolution, so the probe asks exactly what visitors reach.
     */
    private static @NonNull Map<Integer, Integer> servedWorkloads() {
        List<Row> sites = Models.get(SiteModel.class).find()
            .where(SiteModel.UPSTREAM_KIND.eq(InstanceUpstreamKind.ID.toString()))
            .where(SiteModel.INSTANCE_ID.isNotNull())
            .where(SiteModel.ENABLED.eq(true))
            .all();
        Set<Integer> routable = routableSites(sites);
        Map<Integer, Integer> served = new LinkedHashMap<>();
        for (Row site : sites) {
            Integer applicationId = site.get(SiteModel.INSTANCE_ID);
            if (applicationId == null || !routable.contains((Integer) site.get(SiteModel.ID))
                    || !"http".equals(InstanceUpstreamKind.schemeOf(site))) {
                continue;
            }
            Integer consumer = ApplicationReleases.consumerInstanceOf(applicationId);
            URI upstream = ApplicationUpstreams.resolve(applicationId).upstream();
            if (consumer != null && upstream != null && upstream.getPort() > 0) {
                served.putIfAbsent(consumer, upstream.getPort());
            }
        }
        return served;
    }

    /** @return the ids of the sites holding a domain with a hostname, the ones the route table serves */
    private static @NonNull Set<Integer> routableSites(@NonNull List<Row> sites) {
        List<Integer> ids = new ArrayList<>();
        sites.forEach(site -> ids.add(site.get(SiteModel.ID)));
        Set<Integer> routable = new HashSet<>();
        if (ids.isEmpty()) {
            return routable;
        }
        for (Row domain : Models.get(SiteDomainModel.class).find().where(SiteDomainModel.SITE_ID.in(ids)).all()) {
            String hostname = domain.get(SiteDomainModel.HOSTNAME);
            if (hostname != null && !hostname.isBlank()) {
                routable.add(domain.get(SiteDomainModel.SITE_ID));
            }
        }
        return routable;
    }

    /** @return whether the restart check was queued */
    private boolean check(int instanceId, int port) {
        String key = key(instanceId);
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Instant started = instance == null ? null : instance.get(InstanceModel.STARTED_AT);
        if (instance == null || started == null || !restartable(instance)) {
            STREAKS.remove(key);
            return false;
        }
        Target target = new Target(HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID)), port, started);
        Look look = look(instanceId, target);
        Streak streak = STREAKS.compute(key, (k, old) -> {
            Streak now = (old != null && old.target().equals(target) ? old : new Streak(target, 0, List.of()))
                .after(look);
            return now.clear() ? null : now;
        });
        if (streak == null || !(streak.hung() || streak.starving()) || !STREAKS.remove(key, streak)) return false;
        String name = instance.get(InstanceModel.NAME);
        if (!roomForAnotherRestart(key, look.restarts(), false)) {
            tellLeftAlone(key, instanceId, name, look);
            return false;
        }
        InstanceStatusReconciler.redeployInBackground(this.instances, instanceId, name,
            new HungRestart(target, streak.hung()), this.queue);
        return true;
    }

    /** One request to the workload's port and, for an answer that failed, how long its memory held its work up. */
    private @NonNull Look look(int instanceId, @NonNull Target target) {
        Integer status = statusOf(this.probes.apply(target.server()), target.port());
        boolean failed = status != null && (status == 0 || status >= 500);
        return new Look(status, failed ? this.memoryStalled(instanceId) : null);
    }

    /** @return {@link MemoryPressureSupport#memoryStalled}, null where its driver or its server does not say it */
    private @Nullable Double memoryStalled(int instanceId) {
        try {
            InstanceService.Resolved resolved = this.instances.resolve(instanceId);
            Row server = Models.get(HostModel.class).findById(resolved.serverId());
            return server != null && resolved.runtime() instanceof MemoryPressureSupport support
                ? support.memoryStalled(resolved.spec(), HostShell.forHost(server)) : null;
        } catch (IOException | RuntimeException unread) {
            Blast.log("HUNG WORKLOADS: could not read the memory pressure of instance", instanceId, "-",
                unread.getMessage());
            return null;
        }
    }

    /** Tells once per restart that it did not cure the workload, which is left as it is. */
    private static void tellLeftAlone(@NonNull String key, int instanceId, @NonNull String name, @NonNull Look look) {
        Deque<Instant> recent = RESTARTS.get(key);
        Instant last;
        synchronized (recent) {
            last = recent.peekLast();
        }
        if (last == null || last.equals(TOLD.put(key, last))) {
            return;
        }
        Alerts.trySend(NotificationEvents.INSTANCE_CRASH_LOOP, Alerts.about(InstanceModel.MODEL_ID, instanceId),
            HohenheimMicrocopy.ALERT.of("still_stuck_subject").withArg("name", name),
            HohenheimMicrocopy.ALERT.of("still_stuck_body").withArg("name", name).withArg("reason", look.seen()));
    }

    private final class HungRestart implements InstanceStatusReconciler.BackgroundRedeploy {
        private final @NonNull Target target;
        private final boolean hung;

        /** @param hung whether it gave no answer sweep after sweep, so silence is reason enough whatever its memory */
        HungRestart(@NonNull Target target, boolean hung) {
            this.target = target;
            this.hung = hung;
        }

        @Override
        public @NonNull String what() {
            return "restart of an unresponsive workload";
        }

        @Override
        public @Nullable SystemPurpose purpose() {
            return null;
        }

        @Override
        public boolean stillWanted(@NonNull Row current) {
            return restartable(current) && target.started().equals(current.get(InstanceModel.STARTED_AT))
                && target.server() == HostModel.canonicalHostId(current.get(InstanceModel.HOST_ID))
                && Integer.valueOf(target.port()).equals(servedWorkloads().get(current.get(InstanceModel.ID)));
        }

        @Override
        public void run(@NonNull InstanceService service, int id) {
            Look look = look(id, target);
            if (!look.starved() && !(this.hung && look.silent())) return;
            if (!service.restartRunning(id, status -> {
                if (!runs(status.liveness()) || !status.publishedKnown()
                        || status.publishedPorts().stream().noneMatch(binding -> binding.hostPort() == target.port()
                            && PortPublication.TCP.equals(binding.protocol()))) return false;
                Row fresh = Models.get(InstanceModel.class).findById(id);
                return fresh != null && stillWanted(fresh) && roomForAnotherRestart(key(id), look.restarts(), true);
            })) return;
            History.event(Models.get(InstanceModel.class), id,
                Change.fact(HohenheimActivityAction.RESTARTED_UNANSWERED,
                    Map.of(HohenheimActivityAction.REASON_KEY, ConsoleRedaction.storedLine(look.seen(),
                        ConsoleRedaction.secretsOf(id), DeployFailure.UNKNOWN.said(Map.of())))));
        }

        @Override
        public void refused(@NonNull InstanceService service, int id, @NonNull RuntimeException refused) {
            // The restart owns its outcome. A failed check must never stamp a running workload as stopped.
        }
    }

    /**
     * AIDEV-NOTE: an app at its memory limit loses processes to the kernel while its first one lives, and its daemon
     * says so until its next start (Docker's OOMKilled): a restart is what that app needs, so that refuses none.
     */
    private static boolean runs(@NonNull WorkloadLiveness liveness) {
        return switch (liveness) {
            case SERVING, WORKLOAD_DEAD -> true;
            case RESTARTING, UNKNOWN -> false;
        };
    }

    /** Only attempts admitted under the claim spend the restart budget. */
    private static boolean roomForAnotherRestart(@NonNull String key, int most, boolean record) {
        Instant now = Now.instant();
        Deque<Instant> recent = RESTARTS.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (recent) {
            while (!recent.isEmpty() && recent.getFirst().isBefore(now.minus(RESTART_WINDOW))) {
                recent.removeFirst();
            }
            if (recent.size() >= most) {
                return false;
            }
            if (record) recent.addLast(now);
            return true;
        }
    }

    private static boolean restartable(@NonNull Row instance) {
        return InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
            && InstanceModel.CRASH_RESTART.equals(instance.get(InstanceModel.CRASH_POLICY))
            && !InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND));
    }

    /** @return the status code, 0 when the port took the request and gave none in time, null when not established */
    private static @Nullable Integer statusOf(@NonNull PublishedPortProbe lane, int port) {
        if (!lane.accepts(port)) {
            return null;
        }
        try {
            return lane.httpStatus(port, PROBE_PATH);
        } catch (IOException couldNotAsk) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** @return the controller-scoped key of a workload, so another controller's record of the same id never counts */
    private static @NonNull String key(int instanceId) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
    }
}
