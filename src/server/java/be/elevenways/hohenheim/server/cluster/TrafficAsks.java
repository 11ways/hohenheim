package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.security.LinkedServerHostnames;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.hohenheim.server.traffic.MapOpenings;
import be.elevenways.hohenheim.traffic.map.HitVerdict;
import be.elevenways.hohenheim.traffic.map.LinkedTraffic;
import be.elevenways.hohenheim.traffic.map.PlateState;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.net.PinnedFetcher;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * THE traffic of the servers this one manages, for the world maps open here: one held answer a server however many
 * people look, opened with the first of them and ended with the last.
 *
 * AIDEV-NOTE: whom a viewer is shown is asked every second ({@link ServerSight#shown(AccessContext)}), before a second
 * is told: one who loses a server, or whose TV link's maker does, is told to take it away, and hears no more of it. A
 * server that does not answer, and one whose version does not know the call, is only that: nothing of it is guessed or
 * kept. One that comes back is asked anew what its plate starts from, as it is for every viewer who joins.
 * AIDEV-NOTE: a second is stamped with this server's clock as it arrives, so servers whose clocks differ stand in one
 * minute. A caller's plate is found here by its address: the server telling knows no other one's name, and of one kept
 * to chosen people the call stays a visitor's, for every reader ({@link ProtectedVisitors#isOurServer}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TrafficAsks {

    /** How long until a server is asked again that did not answer, and one whose version did not know the call. */
    private static final long AGAIN_MS = 5_000;
    private static final long OLDER_AGAIN_MS = 60_000;

    private static final JobRunnerGroup.Member WORK =
        RuntimeJobs.GROUP.member("hh-linked-traffic", JobRunnerGroup.StopMode.CANCEL);

    private static final Object LOCK = new Object();
    /** One judgement of who is shown what at a time, so an older one never gives back what a newer one took. */
    private static final Object LOOKING = new Object();
    private static final Set<Viewer> VIEWERS = new HashSet<>();
    private static final Map<UUID, Feed> FEEDS = new HashMap<>();
    private static @Nullable ScheduledJob clock;

    private TrafficAsks() {
    }

    /** Somebody who looks at a world map. */
    public static final class Viewer implements AutoCloseable {

        private final @NonNull Supplier<@Nullable AccessContext> sight;
        private final boolean visitors;
        private final @NonNull Consumer<LinkedTraffic> tells;
        /** The servers shown, and whether each one's plate was opened since its answer last began. */
        private final Map<UUID, Boolean> opened = new HashMap<>();

        private Viewer(@NonNull Supplier<@Nullable AccessContext> sight, boolean visitors,
                       @NonNull Consumer<LinkedTraffic> tells) {
            this.sight = sight;
            this.visitors = visitors;
            this.tells = tells;
        }

        private void tell(@NonNull LinkedTraffic told) {
            try {
                this.tells.accept(told);
            } catch (RuntimeException gone) {
                // Its link closed meanwhile: its own end takes it off.
            }
        }

        @Override
        public void close() {
            synchronized (LOCK) {
                VIEWERS.remove(this);
                if (VIEWERS.isEmpty()) {
                    FEEDS.values().forEach(Feed::end);
                    FEEDS.clear();
                    if (clock != null) {
                        clock.cancel();
                        clock = null;
                    }
                }
            }
        }
    }

    /**
     * Has a viewer hear every managed server they are shown, from now until the answer is closed.
     *
     * @param sight    whose sight decides, asked every second; nobody's is none
     * @param visitors whether the viewer is shown visitors' addresses
     */
    public static @NonNull Viewer listen(@NonNull Supplier<@Nullable AccessContext> sight, boolean visitors,
                                         @NonNull Consumer<LinkedTraffic> tells) {
        Viewer viewer = new Viewer(sight, visitors, tells);
        synchronized (LOCK) {
            VIEWERS.add(viewer);
            if (clock == null) {
                clock = WORK.get().scheduleRepeating(TrafficAsks::tick, 1_000);
            }
        }
        WORK.get().fireAndForget(TrafficAsks::tick);
        return viewer;
    }

    /** @return a plate for each managed server the viewer is shown, nothing known of any yet but how its link stands */
    public static @NonNull List<WorldMapView.Opening> unheard(@Nullable AccessContext viewer) {
        return ServerSight.managed(viewer).stream().map(TrafficAsks::unheard).toList();
    }

    private static WorldMapView.@NonNull Opening unheard(@NonNull Row server) {
        return WorldMapView.Opening.unheard(keyOf(server.get(LinkedServerModel.ID)), server.get(LinkedServerModel.NAME),
            countryOf(server), LinkState.of(server) == LinkState.NOT_ANSWERING ? PlateState.AWAY : PlateState.WAITING);
    }

    /** @return the country of the address a linked server answers at, so its plate has its place before it told */
    private static @Nullable String countryOf(@NonNull Row server) {
        Set<String> its = LinkedServerHostnames.INSTANCE.sparedAt(List.of(server.get(LinkedServerModel.BASE_URL)));
        return its == null ? null : its.stream().sorted().map(VisitorCountries.INSTANCE::of).filter(Objects::nonNull)
            .findFirst().orElse(null);
    }

    /** @return the key of a linked server's plate, never one of this server's own */
    public static @NonNull String keyOf(@NonNull UUID server) {
        return "linked-" + server;
    }

    /** @return the plate a call from this address of ours comes from, null for this server and one that has none */
    public static @Nullable String plateAt(@NonNull String address) {
        UUID server = LinkedServerHostnames.INSTANCE.serverAt(address);
        return server == null ? null : keyOf(server);
    }

    private static void tick() {
        try {
            synchronized (LOOKING) {
                ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.LINKED_TRAFFIC, TrafficAsks::look);
            }
        } catch (RuntimeException failed) {
            Blast.log("CLUSTER: who looks at the world map was not judged -", failed.getMessage());
        }
    }

    /** Judges what each viewer is shown, and has exactly those servers tell. */
    private static void look() {
        List<Viewer> viewers;
        synchronized (LOCK) {
            viewers = List.copyOf(VIEWERS);
        }
        Map<Viewer, Map<UUID, Row>> shown = new HashMap<>();
        for (Viewer viewer : viewers) {
            Map<UUID, Row> theirs = new LinkedHashMap<>();
            ServerSight.managed(viewer.sight.get()).forEach(server -> theirs.put(server.get(LinkedServerModel.ID), server));
            shown.put(viewer, theirs);
        }
        synchronized (LOCK) {
            Map<UUID, Row> wanted = new HashMap<>();
            shown.forEach((viewer, theirs) -> {
                if (!VIEWERS.contains(viewer)) {
                    return;
                }
                wanted.putAll(theirs);
                for (UUID known : List.copyOf(viewer.opened.keySet())) {
                    if (!theirs.containsKey(known)) {
                        viewer.opened.remove(known);
                        viewer.tell(new LinkedTraffic(keyOf(known), null, null, null));
                    }
                }
                theirs.forEach((id, server) -> {
                    if (viewer.opened.putIfAbsent(id, false) == null) {
                        Feed feed = FEEDS.get(id);
                        WorldMapView.Opening unheard = unheard(server);
                        viewer.tell(new LinkedTraffic(keyOf(id), feed == null ? unheard.server().state()
                            : (feed.state == PlateState.LIVE ? PlateState.WAITING : feed.state).storageKey(), unheard,
                            null));
                    }
                });
            });
            FEEDS.entrySet().removeIf(entry -> {
                boolean over = !wanted.containsKey(entry.getKey());
                if (over) {
                    entry.getValue().end();
                }
                return over;
            });
            wanted.forEach((id, server) -> FEEDS.computeIfAbsent(id, any -> new Feed(id)).goOn(server));
        }
    }

    /** One server's traffic. */
    private static final class Feed {

        private final @NonNull UUID id;
        private volatile @NonNull PlateState state = PlateState.WAITING;
        private PinnedFetcher.@Nullable Abandon held;
        private boolean opening;
        private boolean over;
        private long againAtMs;
        private long lastSecond;

        Feed(@NonNull UUID id) {
            this.id = id;
        }

        /** Asks what is not being asked: its seconds, and its opening for viewers who have none. Under the lock. */
        void goOn(@NonNull Row server) {
            if (this.held == null && Now.monotonicNanos() / 1_000_000 >= this.againAtMs) {
                PinnedFetcher.Abandon abandon = new PinnedFetcher.Abandon();
                this.held = abandon;
                WORK.get().fireAndForget(() -> this.watch(server, abandon));
            } else if (this.held != null && !this.opening && this.state != PlateState.WAITING && VIEWERS.stream()
                    .anyMatch(viewer -> Boolean.FALSE.equals(viewer.opened.get(this.id)))) {
                this.opening = true;
                WORK.get().fireAndForget(() -> this.open(server));
            }
        }

        void end() {
            this.over = true;
            if (this.held != null) {
                this.held.abandon();
            }
        }

        private void watch(@NonNull Row server, PinnedFetcher.@NonNull Abandon abandon) {
            PlateState after = PlateState.AWAY;
            try {
                if (!LinkedServers.stopsSending(server)) {
                    after = LinkCalls.watchTraffic(server.get(LinkedServerModel.BASE_URL),
                        server.get(LinkedServerModel.LINK_KEY), second -> this.heard(server, second), abandon)
                        ? PlateState.OLDER : PlateState.AWAY;
                }
            } catch (RuntimeException failed) {
                Blast.log("CLUSTER: the traffic of a linked server broke off -", failed.getMessage());
            }
            synchronized (LOCK) {
                this.held = null;
                this.againAtMs = Now.monotonicNanos() / 1_000_000 + (after == PlateState.OLDER ? OLDER_AGAIN_MS : AGAIN_MS);
                this.stands(after);
            }
        }

        /** Tells every viewer how it stands; each opens its plate anew once it tells again. Under the lock. */
        private void stands(@NonNull PlateState state) {
            this.state = state;
            if (this.over) {
                return;
            }
            for (Viewer viewer : VIEWERS) {
                if (viewer.opened.replace(this.id, false) != null) {
                    viewer.tell(new LinkedTraffic(keyOf(this.id), state.storageKey(), null, null));
                }
            }
        }

        private void open(@NonNull Row server) {
            WorldMapView.Opening opening = null;
            try {
                Map<String, Object> told = LinkCalls.trafficOpening(server.get(LinkedServerModel.BASE_URL),
                    server.get(LinkedServerModel.LINK_KEY));
                opening = told == null ? null : TrafficWire.read(told, keyOf(this.id),
                    server.get(LinkedServerModel.NAME), Now.instant());
            } catch (RuntimeException failed) {
                Blast.log("CLUSTER: a linked server did not say what its traffic starts from -", failed.getMessage());
            }
            synchronized (LOCK) {
                this.opening = false;
                if (opening == null || this.over || this.state != PlateState.LIVE) {
                    return;
                }
                WorldMapView.Server said = opening.server();
                String country = said.country() == null ? countryOf(server) : said.country();
                WorldMapView.Opening bare = new WorldMapView.Opening(said.standing(country, null), opening.refused(),
                    opening.before(), List.of(), null);
                // Its own Traffic page has its report: who opens it signs in there as themselves.
                WorldMapView.Opening whole = new WorldMapView.Opening(said.standing(country,
                    server.get(LinkedServerModel.BASE_URL) + CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC)
                        .toUrl()), opening.refused(), opening.before(), opening.told(), opening.signedIn());
                for (Viewer viewer : VIEWERS) {
                    if (viewer.opened.replace(this.id, false, true)) {
                        viewer.tell(new LinkedTraffic(keyOf(this.id), PlateState.LIVE.storageKey(),
                            viewer.visitors ? whole : bare, null));
                    }
                }
            }
        }

        private void heard(@NonNull Row server, @NonNull Map<?, ?> told) {
            synchronized (LOCK) {
                if (this.over) {
                    return;
                }
                this.state = PlateState.LIVE;
                this.lastSecond = Math.max(this.lastSecond + 1, Now.instant().getEpochSecond());
                LiveHits second = TrafficWire.read(told, this.lastSecond, address -> facts(server, address));
                LiveHits bare = null;
                for (Viewer viewer : VIEWERS) {
                    if (!Boolean.TRUE.equals(viewer.opened.get(this.id))) {
                        continue;
                    }
                    if (!viewer.visitors && bare == null) {
                        bare = new LiveHits(second.second(), second.sources().stream()
                            .map(LiveSource::withoutVisitors).toList());
                    }
                    viewer.tell(new LinkedTraffic(keyOf(this.id), PlateState.LIVE.storageKey(), null,
                        viewer.visitors ? second : bare));
                }
            }
        }

        /** @return what a call the server says is one of ours is drawn with here */
        private static @NonNull HitFacts facts(@NonNull Row server, @NonNull String address) {
            Set<String> its = LinkedServerHostnames.INSTANCE.sparedAt(List.of(server.get(LinkedServerModel.BASE_URL)));
            if (address.isEmpty() || !ProtectedVisitors.outside(address) || its != null && its.contains(address)) {
                return new HitFacts(null, HitVerdict.OWN.storageKey());
            }
            if (!ProtectedVisitors.isOurServer(address)) {
                return new HitFacts(VisitorCountries.INSTANCE.of(address), null);
            }
            String from = plateAt(address);
            return new HitFacts(from == null ? MapOpenings.key() : from,
                HitVerdict.OWN.storageKey());
        }
    }
}
