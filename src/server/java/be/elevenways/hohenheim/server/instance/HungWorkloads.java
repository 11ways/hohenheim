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
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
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
 * Restarts a running workload a site serves once it keeps accepting connections without answering HTTP: a hang its
 * container never reports, since the process is still alive.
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
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HungWorkloads {

    /** Sweeps in a row a workload may connect without answering before it is restarted. */
    static final int MISSES_BEFORE_RESTART = 3;

    /** Restarts within {@link #RESTART_WINDOW} after which a still-hanging workload is left alone. */
    static final int RESTARTS_BEFORE_GIVING_UP = 3;

    /** The window {@link #RESTARTS_BEFORE_GIVING_UP} counts in. */
    static final Duration RESTART_WINDOW = Duration.ofHours(1);

    /** The path every probe asks: what the site's root request reaches. */
    private static final String PROBE_PATH = "/";

    private record Target(int server, int port, @NonNull Instant started) {}
    private record Streak(@NonNull Target target, int misses) {}

    private static final Map<String, Streak> MISSES = new ConcurrentHashMap<>();

    private static final Map<String, Deque<Instant>> RESTARTS = new ConcurrentHashMap<>();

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
        MISSES.keySet().retainAll(keys);
        List<Integer> queued = new ArrayList<>();
        served.forEach((instanceId, port) -> {
            try {
                if (check(instanceId, port)) {
                    queued.add(instanceId);
                }
            } catch (RuntimeException failed) {
                MISSES.remove(key(instanceId));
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
            MISSES.remove(key);
            return false;
        }
        Target target = new Target(HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID)), port, started);
        if (unanswered(this.probes.apply(target.server()), port) == null) {
            MISSES.remove(key);
            return false;
        }
        Streak streak = MISSES.compute(key, (k, old) -> old != null && old.target().equals(target)
            ? new Streak(target, old.misses() + 1) : new Streak(target, 1));
        if (streak.misses() < MISSES_BEFORE_RESTART || !MISSES.remove(key, streak)) return false;
        String name = instance.get(InstanceModel.NAME);
        if (!roomForAnotherRestart(key, false)) {
            InstanceConsoles.alertCrashLoop(instanceId, name);
            return false;
        }
        InstanceStatusReconciler.redeployInBackground(this.instances, instanceId, name,
            new HungRestart(target), this.queue);
        return true;
    }

    private final class HungRestart implements InstanceStatusReconciler.BackgroundRedeploy {
        private final @NonNull Target target;

        HungRestart(@NonNull Target target) {
            this.target = target;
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
            Microcopy failure = unanswered(probes.apply(target.server()), target.port());
            if (failure == null) return;
            if (!service.restartRunning(id, status -> {
                if (status.liveness() != WorkloadLiveness.SERVING || !status.publishedKnown()
                        || status.publishedPorts().stream().noneMatch(binding -> binding.hostPort() == target.port()
                            && PortPublication.TCP.equals(binding.protocol()))) return false;
                Row fresh = Models.get(InstanceModel.class).findById(id);
                return fresh != null && stillWanted(fresh) && roomForAnotherRestart(key(id), true);
            })) return;
            History.event(Models.get(InstanceModel.class), id,
                Change.fact(HohenheimActivityAction.RESTARTED_UNANSWERED,
                    Map.of(HohenheimActivityAction.REASON_KEY, ConsoleRedaction.storedLine(failure,
                        ConsoleRedaction.secretsOf(id), DeployFailure.UNKNOWN.said(Map.of())))));
        }

        @Override
        public void refused(@NonNull InstanceService service, int id, @NonNull RuntimeException refused) {
            // The restart owns its outcome. A failed check must never stamp a running workload as stopped.
        }
    }

    /** Only attempts admitted under the claim spend the restart budget. */
    private static boolean roomForAnotherRestart(@NonNull String key, boolean record) {
        Instant now = Now.instant();
        Deque<Instant> recent = RESTARTS.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (recent) {
            while (!recent.isEmpty() && recent.getFirst().isBefore(now.minus(RESTART_WINDOW))) {
                recent.removeFirst();
            }
            if (recent.size() >= RESTARTS_BEFORE_GIVING_UP) {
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

    /** @return why the port connects but answers no HTTP, null when it answers, refuses or could not be asked */
    private static @Nullable Microcopy unanswered(@NonNull PublishedPortProbe lane, int port) {
        if (!lane.accepts(port)) {
            return null;
        }
        try {
            return lane.httpStatus(port, PROBE_PATH) > 0 ? null : HohenheimMicrocopy.VIOLATIONS
                .of("workload_no_http_answer").withArg("seconds", PublishedPortProbe.HTTP_WAIT.toSeconds());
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
