package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.OutsideAsks;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.traffic.common.TrafficHit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The round of checks from outside, every minute in the check of the linked servers: the server that leads it (a
 * master, or a server linked to nothing) asks every target itself, has each server it manages ask the targets that
 * are not its own (the {@code ask} call), judges each target by THE ONE RULE, moves its own outages on, hands each
 * managed server the verdicts of its own and counts the round into the asks store.
 *
 * AIDEV-NOTE: a managed server never leads: it asks only when its master calls ({@link #answer}), and asks its own
 * addresses at its own listener and its own things only it can ask (a ping, a secret header, a report) then too. A
 * server whose build has no {@code ask} answers 404 and is simply not asked from. The counting is the leader's alone:
 * per target one hit, the round's verdict (its status, or the reason's per family) with the fastest answer's time,
 * and one hit per asker under {@code <key>@<asker>}, that asker's own worst family; a round nobody could ask counts
 * nothing, a gap in the marks. The calls go out at most {@link #ASKS_AT_ONCE} at a time on a runtime pool, so a
 * stopping runtime lets a running ask end before the datasources close.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckRounds {

    /** How many asks run at the same time. */
    static final int ASKS_AT_ONCE = 16;

    /** The separator of a per-asker source: {@code <target key>@<asker>}. */
    public static final String PER_ASKER = "@";

    private static final JobRunnerGroup.Member ASKS =
        RuntimeJobs.GROUP.member("hh-outside-asks", JobRunnerGroup.StopMode.DRAIN, ASKS_AT_ONCE);

    /**
     * The askers the last round found blind over every family they asked: each is itself the finding. On a server
     * that leads, every asker; on a managed server, itself alone, as its master told it.
     */
    private static volatile @NonNull Set<String> blind = Set.of();

    /**
     * Why each target the last round could not ask at all was not asked, by key; none for one asked or nothing wrong.
     * On a managed server, its own targets', as its master told it.
     */
    private static volatile @NonNull Map<String, CheckUnasked> unasked = Map.of();

    /**
     * When the certificate each web target last answered with ends, by key: kept from the newest round in which it
     * answered over https, so a failing round does not forget it.
     */
    private static volatile @NonNull Map<String, Instant> certificates = Map.of();

    private CheckRounds() {
    }

    /**
     * What one round saw and decided.
     *
     * @param sightings every asker's, this server's first
     * @param verdicts  per target key
     */
    public record Round(@NonNull List<CheckRule.Sighting> sightings, @NonNull Map<String, CheckRule.Verdict> verdicts) {
    }

    /** @return the askers the last round found reaching nothing outside themselves */
    public static @NonNull Set<String> blindAskers() {
        return blind;
    }

    /**
     * @return why the last round led here could not ask the target at all, null when it was asked or nothing is
     *         wrong; a screen says it in its short words, as no mark and no outage would say nothing
     */
    public static @Nullable CheckUnasked unasked(@NonNull String key) {
        return unasked.get(key);
    }

    /** @return when the certificate the target last answered with ends, null when none was seen */
    public static @Nullable Instant certificateEnds(@NonNull String key) {
        return certificates.get(key);
    }

    /**
     * Leads a round where this server leads one: it has no master.
     *
     * @return how many targets it judged; none where it does not lead
     */
    public static int lead() {
        if (LinkedServers.master() != null) {
            return 0;
        }
        ProxyServer proxy = ServerMain.getProxyServer();
        return lead(new CheckAsker(LinkedServers.ownName(), CheckAsker.ownFamilies(), CheckAsker.Listener.of(proxy)),
            proxy == null ? null : proxy.getDispatcher()).verdicts().size();
    }

    /**
     * Leads one round as {@code asker}.
     *
     * @param dispatcher the running proxy's, for the inside reading the gap rule reads
     */
    public static @NonNull Round lead(@NonNull CheckAsker asker, @Nullable SiteDispatcher dispatcher) {
        List<CheckTarget> own = CheckTargets.here(asker.name());
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Row> managed = managed(names);
        Map<String, List<CheckTarget>> peers = CheckTargets.ofPeers(names);
        List<CheckTarget> all = new ArrayList<>(own);
        peers.values().forEach(all::addAll);
        List<CheckRule.Sighting> sightings = new ArrayList<>();
        sightings.add(ask(asker, all));
        sightings.addAll(remote(managed, names, all, true));
        return judged(asker, own, peers, managed, all, sightings, dispatcher);
    }

    /**
     * The servers that ask in this server's rounds, as a screen names them: its master first where it has one (which
     * leads them), itself, and the servers it manages that still send.
     *
     * @return their names, never empty
     */
    public static @NonNull List<String> askerNames() {
        List<String> askers = new ArrayList<>();
        Row master = LinkedServers.master();
        if (master != null) {
            askers.add(String.valueOf((Object) master.get(LinkedServerModel.NAME)));
        }
        askers.add(LinkedServers.ownName());
        Map<String, String> names = new LinkedHashMap<>();
        managed(names);
        askers.addAll(names.values());
        return askers;
    }

    /**
     * @param names filled with each one's name by its key
     * @return the servers this one manages that still send, by their key (their linked-server id)
     */
    private static @NonNull Map<String, Row> managed(@NonNull Map<String, String> names) {
        Map<String, Row> managed = new LinkedHashMap<>();
        for (Row row : LinkedServers.all()) {
            if (LinkedServers.roleOf(row) == LinkRole.MANAGES && !LinkedServers.stopsSending(row)) {
                String key = ClusterRecords.peerKey(row);
                managed.put(key, row);
                names.put(key, String.valueOf((Object) row.get(LinkedServerModel.NAME)));
            }
        }
        return managed;
    }

    /**
     * Judges a round from its sightings, moves this server's own outages on, hands each managed server its verdicts
     * and counts the round: the half of {@link #lead} after every asker was heard.
     */
    static @NonNull Round judged(@NonNull CheckAsker asker, @NonNull List<CheckTarget> own,
                                 @NonNull Map<String, List<CheckTarget>> peers, @NonNull Map<String, Row> managed,
                                 @NonNull List<CheckTarget> all, @NonNull List<CheckRule.Sighting> sightings,
                                 @Nullable SiteDispatcher dispatcher) {
        Map<String, Map<String, int[]>> tallies = CheckRule.tallies(sightings);
        Map<String, Set<String>> blindOver = CheckRule.blind(tallies);
        Set<String> blindNow = new LinkedHashSet<>();
        for (CheckRule.Sighting sighting : sightings) {
            Set<String> over = blindOver.get(sighting.asker());
            if (over != null && !over.isEmpty() && over.size() == askedFamilies(sighting).size()) {
                blindNow.add(sighting.asker());
            }
        }
        Set<String> wasBlind = blind;
        blind = Set.copyOf(blindNow);
        Map<String, CheckRule.Verdict> verdicts = new LinkedHashMap<>();
        Map<String, CheckUnasked> unaskedNow = new LinkedHashMap<>();
        Map<String, Instant> certificatesNow = new LinkedHashMap<>();
        for (CheckTarget target : all) {
            CheckRule.Verdict verdict = CheckRule.judge(target.key(), sightings, tallies);
            verdicts.put(target.key(), verdict);
            CheckUnasked why = verdict.state() == CheckRule.State.UNASKED ? whyUnasked(target.key(), sightings) : null;
            if (why != null) {
                unaskedNow.put(target.key(), why);
            }
            Instant ends = verdict.fastest() == null ? null : verdict.fastest().certificateEnds();
            ends = ends != null ? ends : certificates.get(target.key());
            if (ends != null) {
                certificatesNow.put(target.key(), ends);
            }
        }
        unasked = Map.copyOf(unaskedNow);
        certificates = Map.copyOf(certificatesNow);
        SiteOutages.outside(own, verdictsOf(own, verdicts), dispatcher);
        for (Map.Entry<String, Row> server : managed.entrySet()) {
            String name = String.valueOf((Object) server.getValue().get(LinkedServerModel.NAME));
            List<CheckTarget> theirTargets = peers.getOrDefault(server.getKey(), List.of());
            List<CheckRule.Verdict> theirs = verdictsOf(theirTargets, verdicts);
            boolean blindChanged = blindNow.contains(name) || wasBlind.contains(name);
            if (!theirs.isEmpty() || blindChanged) {
                // The facts of the round that concern it ride the verdicts' own call: its own targets' reasons for
                // not being asked, and whether it is itself blind, so its own panel says both.
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("verdicts", CheckWire.verdicts(theirs));
                Map<String, Object> why = new LinkedHashMap<>();
                for (CheckTarget target : theirTargets) {
                    CheckUnasked reason = unaskedNow.get(target.key());
                    if (reason != null) {
                        why.put(target.key(), reason.token());
                    }
                }
                body.put("unasked", why);
                body.put("blind", blindNow.contains(name));
                OutsideAsks.ask(server.getValue(), body);
            }
        }
        count(all, verdicts, Now.instant());
        return new Round(sightings, verdicts);
    }

    /** @return the reason an asker gave for not asking the target, null when none gave one */
    private static @Nullable CheckUnasked whyUnasked(@NonNull String key,
                                                    @NonNull List<CheckRule.Sighting> sightings) {
        for (CheckRule.Sighting sighting : sightings) {
            for (CheckAnswer answer : sighting.answers().getOrDefault(key, Map.of()).values()) {
                if (answer instanceof CheckAnswer.NotAsked notAsked && notAsked.why() != null) {
                    return notAsked.why();
                }
            }
        }
        return null;
    }

    /**
     * The asked side of the call: applies the verdicts of this server's own targets its master hands it, and asks
     * what it is asked plus its own addresses (at its own listener) and its own things only it can ask.
     *
     * @return the answer's body: what it saw, or how many verdicts it took
     */
    public static @NonNull Map<String, Object> answer(@NonNull Map<String, Object> body) {
        ProxyServer proxy = ServerMain.getProxyServer();
        return answer(body, new CheckAsker(LinkedServers.ownName(), CheckAsker.ownFamilies(),
            CheckAsker.Listener.of(proxy)), proxy == null ? null : proxy.getDispatcher());
    }

    /**
     * Asks one target once now, as a round would: from this server and, where it leads, from each server it manages
     * that may ask it. Nothing is judged, counted, kept or told: the watch form's "Asked just now".
     *
     * @return every asker's sighting, this server's first; empty when none may ask it
     */
    public static @NonNull List<CheckRule.Sighting> askNow(@NonNull CheckTarget target) {
        ProxyServer proxy = ServerMain.getProxyServer();
        CheckAsker asker = new CheckAsker(LinkedServers.ownName(), CheckAsker.ownFamilies(),
            CheckAsker.Listener.of(proxy));
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Row> managed = LinkedServers.master() == null ? managed(names) : Map.of();
        List<CheckRule.Sighting> sightings = new ArrayList<>();
        CheckRule.Sighting own = ask(asker, List.of(target));
        if (!own.answers().isEmpty()) {
            sightings.add(own);
        }
        sightings.addAll(remote(managed, names, List.of(target), false));
        return sightings;
    }

    /** {@link #answer(Map)} as {@code asker}. */
    static @NonNull Map<String, Object> answer(@NonNull Map<String, Object> body, @NonNull CheckAsker asker,
                                               @Nullable SiteDispatcher dispatcher) {
        List<CheckTarget> own = CheckTargets.here(asker.name());
        List<CheckRule.Verdict> verdicts = CheckWire.verdictsOf(body.get("verdicts"));
        if (!verdicts.isEmpty()) {
            SiteOutages.outside(own, verdicts, dispatcher);
        }
        if (body.containsKey("verdicts")) {
            told(body);
        }
        if (!body.containsKey("ask")) {
            return Map.of("taken", verdicts.size());
        }
        List<CheckTarget> targets = new ArrayList<>(CheckWire.targetsOf(body.get("ask")));
        // Outside a round (the watch form's "Asked just now") its master asks only what it sent.
        if (!Boolean.FALSE.equals(body.get("own"))) {
            for (CheckTarget target : own) {
                if (asker.asksItself(target) || target.askedByOwnerOnly()) {
                    targets.add(target);
                }
            }
        }
        return CheckWire.sighting(ask(asker, targets));
    }

    /**
     * Keeps the facts of the round its master told this managed server with its verdicts: why its own targets could
     * not be asked, and whether it is itself blind; a body from a build that tells neither keeps nothing.
     */
    private static void told(@NonNull Map<String, Object> body) {
        Map<String, CheckUnasked> why = new LinkedHashMap<>();
        if (body.get("unasked") instanceof Map<?, ?> reasons) {
            for (Map.Entry<?, ?> reason : reasons.entrySet()) {
                CheckUnasked known = CheckUnasked.forToken(reason.getValue());
                if (reason.getKey() instanceof String key && known != null) {
                    why.put(key, known);
                }
            }
        }
        unasked = Map.copyOf(why);
        blind = Boolean.TRUE.equals(body.get("blind")) ? Set.of(LinkedServers.ownName()) : Set.of();
    }

    /**
     * Asks every target this asker may ask: its own addresses at its own listener, a thing only its owner asks only
     * when it is that owner, a kind asked per family once over every family it has. What reached this server (a
     * report) is judged as asked of itself: its answer never depends on seeing out, so the rule takes it as said.
     */
    static CheckRule.@NonNull Sighting ask(@NonNull CheckAsker asker, @NonNull List<CheckTarget> targets) {
        Map<String, Map<String, CheckAnswer>> answers = new ConcurrentHashMap<>();
        Set<String> self = ConcurrentHashMap.newKeySet();
        List<CompletableFuture<Void>> jobs = new ArrayList<>();
        for (CheckTarget target : targets) {
            CheckKind kind = CheckKinds.get(target.kind());
            boolean owner = asker.name().equals(target.owner());
            if (kind == null || (target.askedByOwnerOnly() && !owner) || !target.askedBy(asker.name())
                    || answers.containsKey(target.key())) {
                continue;
            }
            Map<String, CheckAnswer> seen = new ConcurrentHashMap<>();
            answers.put(target.key(), seen);
            if (asker.asksItself(target) || !kind.asksOut()) {
                self.add(target.key());
                jobs.add(job(() -> seen.put(CheckRule.ANY, kind.ask(target, null, asker))));
            } else if (target.siteId() != null && owner) {
                // Its own address with no listener to ask it at: nothing to say.
                answers.remove(target.key());
            } else if (kind.perFamily()) {
                for (CheckFamily family : asker.families()) {
                    jobs.add(job(() -> seen.put(family.token(), kind.ask(target, family, asker))));
                }
            } else {
                jobs.add(job(() -> seen.put(CheckRule.ANY, kind.ask(target, null, asker))));
            }
        }
        for (CompletableFuture<Void> job : jobs) {
            job.join();
        }
        return new CheckRule.Sighting(asker.name(), Set.copyOf(self), new LinkedHashMap<>(answers));
    }

    /** @return one ask on the pool; a failure of the ask itself is logged and leaves its answer out */
    private static @NonNull CompletableFuture<Void> job(@NonNull Runnable ask) {
        try {
            return ASKS.get().runAsync(ask).handle((done, failed) -> {
                if (failed != null) {
                    Blast.log("OUTSIDE CHECKS: an ask failed -", AsyncFailures.cause(failed).getMessage());
                }
                return null;
            });
        } catch (IllegalStateException stopping) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * @param round whether this is a round, in which each server also asks its own addresses and the things only it
     *              asks; false asks only {@code all}, and a server none of them falls to is not called
     * @return what each managed server saw, asked at the same time; a server that could not be heard is absent
     */
    private static @NonNull List<CheckRule.Sighting> remote(@NonNull Map<String, Row> managed,
                                                           @NonNull Map<String, String> names,
                                                           @NonNull List<CheckTarget> all, boolean round) {
        List<CompletableFuture<CheckRule.Sighting>> calls = new ArrayList<>();
        for (Map.Entry<String, Row> server : managed.entrySet()) {
            String name = names.get(server.getKey());
            List<CheckTarget> theirs = new ArrayList<>();
            for (CheckTarget target : all) {
                // A server asks no target it owns unless that target names it as its one asker.
                if ((!target.owner().equals(name) || name.equals(target.askedFrom())) && !target.askedByOwnerOnly()
                        && target.askedBy(name)) {
                    theirs.add(target);
                }
            }
            if (!round && theirs.isEmpty()) {
                continue;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ask", CheckWire.targets(theirs));
            if (!round) {
                body.put("own", false);
            }
            try {
                calls.add(ASKS.get().callAsync(() -> {
                    Map<String, Object> answer = OutsideAsks.ask(server.getValue(), body);
                    return answer == null ? null : CheckWire.sightingOf(answer);
                }).exceptionally(failed -> null));
            } catch (IllegalStateException stopping) {
                break;
            }
        }
        List<CheckRule.Sighting> sightings = new ArrayList<>();
        for (CompletableFuture<CheckRule.Sighting> call : calls) {
            CheckRule.Sighting sighting = call.join();
            if (sighting != null) {
                sightings.add(sighting);
            }
        }
        return sightings;
    }

    /** Counts the round: one hit per counted target, one per asker that asked it. */
    static void count(@NonNull List<CheckTarget> targets, @NonNull Map<String, CheckRule.Verdict> verdicts,
                      @NonNull Instant now) {
        for (CheckTarget target : targets) {
            CheckRule.Verdict verdict = verdicts.get(target.key());
            Integer status = verdict == null ? null : verdict.counted();
            if (status == null) {
                continue;
            }
            // A failed round counts no time: its answer time would be read as a slow answer that never counted.
            long micros = verdict.fastest() == null || CheckFailure.ofStatus(status) != null ? 0L
                : verdict.fastest().micros();
            HohenheimTraffic.count(HohenheimTraffic.Counted.ASKS, hit(target, target.key(), status, micros, "round",
                now));
            for (Map.Entry<String, Integer> asker : verdict.perAsker().entrySet()) {
                HohenheimTraffic.count(HohenheimTraffic.Counted.ASKS, hit(target,
                    target.key() + PER_ASKER + asker.getKey(), asker.getValue(), 0L, asker.getKey(), now));
            }
        }
    }

    private static @NonNull TrafficHit hit(@NonNull CheckTarget target, @NonNull String source, int status,
                                           long micros, @NonNull String asker, @NonNull Instant now) {
        return new TrafficHit(now, source, target.shownAddress(), "/", target.kind(), status, 0L, -1L, micros, asker,
            null, null);
    }

    private static @NonNull List<CheckRule.Verdict> verdictsOf(@NonNull List<CheckTarget> targets,
                                                               @NonNull Map<String, CheckRule.Verdict> verdicts) {
        List<CheckRule.Verdict> of = new ArrayList<>();
        for (CheckTarget target : targets) {
            CheckRule.Verdict verdict = verdicts.get(target.key());
            if (verdict != null) {
                of.add(verdict);
            }
        }
        return of;
    }

    /** @return the family tokens an asker asked any target over from outside */
    private static @NonNull Set<String> askedFamilies(CheckRule.@NonNull Sighting sighting) {
        Set<String> families = new LinkedHashSet<>();
        sighting.answers().forEach((key, seen) -> {
            if (!sighting.selfAsked().contains(key)) {
                seen.forEach((family, answer) -> {
                    if (!(answer instanceof CheckAnswer.NotAsked)) {
                        families.add(family);
                    }
                });
            }
        });
        return families;
    }
}
