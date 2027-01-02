package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.cluster.OutsideAsks;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.proxy.AskProofs;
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
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The round of checks from outside, every minute in the check of the linked servers: the server that leads it (a
 * master, a server linked to nothing, or one whose master may only look: {@link #leads}) has each target asked ONCE
 * while it answers, by one asking server over one family in turn, and by every asking server over every family when
 * that ask does not answer; it judges each target by THE ONE RULE, moves its own outages on, hands each managed server
 * the verdicts of its own and counts the round into the asks store.
 *
 * AIDEV-NOTE: WHAT IS TOLD OF A SERVER KEPT TO PEOPLE ({@link Askers}): an ask carries the app's name, its address and
 * its server's name and addresses, so the targets of a managed server whose people are chosen are asked by this server
 * and by that server alone, never by another one. A managed server that lets its master only look refuses the call, so
 * it is no part of its master's round at all, kept or not: it leads one over its own targets and tells its own people,
 * and its master's lists say that it does ({@link CheckUnasked#CHECKED_THERE}).
 *
 * AIDEV-NOTE: any other managed server never leads: it asks only when its master calls ({@link #answer}), and asks its own
 * addresses at its own listener only when its master names them, and its own things only it can ask (a ping, a secret
 * header, a report) in every round's first call. A server whose build has no {@code ask} answers 404 and is simply not
 * asked from. The counting is the leader's alone: per target one hit, the round's verdict (its status, or the
 * reason's per family) with the fastest answer's time, and one hit per asker that asked it under
 * {@code <key>@<asker>}, that asker's own worst family; a round nobody could ask counts nothing, a gap in the marks.
 * The calls go out at most {@link #ASKS_AT_ONCE} at a time on a runtime pool, so a stopping runtime lets a running ask
 * end before the datasources close.
 *
 * AIDEV-NOTE: THE TURN. A target's askers are every asking server that may ask it from outside and was heard in the
 * last round; its turn is (the round's minute + its key's hash) over its askers times its families, the family first,
 * so consecutive rounds alternate the family, every asker takes its turn and nothing of it is stored. An ask in turn
 * that does not answer is asked again in the SAME round (the second pass) by every other asker over every family, by
 * the asker whose turn it was over the families it did not ask, and by the target's own server of itself; an asker
 * that heard nothing else answer over a family this round then also asks one target that answered someone over it (a
 * witness), so its failure counts exactly as it did when every asker asked everything. A target is asked by everyone
 * over everything until it answered so in {@link #CALM_AFTER} rounds in a row (so also for the first rounds after this
 * server starts): a run of failures, and the two answering rounds that close an outage, are judged on every asker and
 * family as before. A family that fails alone is found in the round its turn comes: the next round, or, where the
 * asker whose turn it is has no address of that family (it then asks the other), the next turn of one that has.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckRounds {

    /** How many asks run at the same time. */
    static final int ASKS_AT_ONCE = 16;

    /** The separator of a per-asker source: {@code <target key>@<asker>}. */
    public static final String PER_ASKER = "@";

    /** How many rounds in a row a target answers every asker over every family before it is asked in turns. */
    public static final int CALM_AFTER = 2;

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

    /**
     * Per target key, how many rounds in a row (at most {@link #CALM_AFTER}) it answered while every asker asked it
     * over every family; held by the server that leads, empty at its start.
     */
    private static volatile @NonNull Map<String, Integer> calm = Map.of();

    /** The managed servers heard in the last round led here, null before the first. */
    private static volatile @Nullable Set<String> heardLast = null;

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

    /**
     * A server this one manages, as a round reaches it.
     *
     * @param targets     its own targets, as this server keeps them
     * @param asksOthers  whether it takes turns asking what is not its own: never one kept to people, whose name would
     *                    stand with every outage it saw and whose own targets no third server is told ({@link Askers})
     * @param call        its {@code ask} call
     */
    public record Peer(@NonNull String name, @NonNull List<CheckTarget> targets, boolean asksOthers,
                       @NonNull Call call) {
    }

    /** The {@code ask} call to one managed server. */
    @FunctionalInterface
    public interface Call {

        /** @return the answer's body, null when it was not heard */
        @Nullable Map<String, Object> ask(@NonNull Map<String, Object> body);
    }

    /**
     * Who asks what in a round.
     *
     * @param names the servers that take turns, the leader first
     * @param kept  the managed servers kept to chosen people
     */
    private record Askers(@NonNull List<String> names, @NonNull Set<String> kept) {

        static @NonNull Askers of(@NonNull String leader, @NonNull List<Peer> peers) {
            List<String> names = new ArrayList<>();
            names.add(leader);
            Set<String> kept = new HashSet<>();
            for (Peer peer : peers) {
                if (peer.asksOthers()) {
                    names.add(peer.name());
                } else {
                    kept.add(peer.name());
                }
            }
            return new Askers(names, kept);
        }

        /**
         * The servers that may ask a target from outside, in the round's order: the leader, unless it is the target's
         * own server (which asks its own address only of itself), and each managed server but its own, unless it is the
         * one the target names. A target of a server kept to people is told to no third server.
         */
        @NonNull List<String> of(@NonNull CheckTarget target) {
            String leader = this.names.getFirst();
            List<String> candidates = this.kept.contains(target.owner()) ? List.of(leader, target.owner())
                : this.names;
            List<String> askers = new ArrayList<>();
            for (String name : candidates) {
                boolean may = name.equals(leader) ? target.siteId() == null || !name.equals(target.owner())
                    : !target.owner().equals(name) || name.equals(target.askedFrom());
                if (may && target.askedBy(name)) {
                    askers.add(name);
                }
            }
            return askers;
        }
    }

    /**
     * One target as an asker asks it in one pass of a round.
     *
     * @param turn     the one family it is asked over, or the next the asker has when the name has no address of it;
     *                 null for none
     * @param families the only families it is asked over; null for every one (and with a turn)
     */
    record Ask(@NonNull CheckTarget target, @Nullable CheckFamily turn, @Nullable Set<CheckFamily> families) {

        /** An ask over every family the asker has. */
        Ask(@NonNull CheckTarget target) {
            this(target, null, null);
        }

        /** @return this ask and another of the same target as one: over every family either asks */
        @NonNull Ask with(@NonNull Ask other) {
            if (this.families == null && this.turn == null || other.families == null && other.turn == null) {
                return new Ask(this.target);
            }
            Set<CheckFamily> union = EnumSet.noneOf(CheckFamily.class);
            for (Ask each : List.of(this, other)) {
                if (each.turn != null) {
                    union.add(each.turn);
                }
                if (each.families != null) {
                    union.addAll(each.families);
                }
            }
            return new Ask(this.target, null, union);
        }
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
     * @return whether this server leads the round over its own targets: it has no master, or its master may only look
     *         here, and so neither asks them nor tells this server how they do
     */
    public static boolean leads() {
        return !MasterReach.masterDoes();
    }

    /**
     * Leads a round where this server leads one ({@link #leads}).
     *
     * @return how many targets it judged; none where it does not lead
     */
    public static int lead() {
        if (!leads()) {
            return 0;
        }
        ProxyServer proxy = ServerMain.getProxyServer();
        return lead(new CheckAsker(LinkedServers.ownName(), CheckAsker.ownFamilies(), CheckAsker.Listener.of(proxy)),
            proxy == null ? null : proxy.getDispatcher()).verdicts().size();
    }

    /**
     * Leads one round as {@code asker} over its own targets and the servers it manages.
     *
     * @param dispatcher the running proxy's, for the inside reading the gap rule reads
     */
    public static @NonNull Round lead(@NonNull CheckAsker asker, @Nullable SiteDispatcher dispatcher) {
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Row> managed = managed(names);
        Map<String, List<CheckTarget>> targets = CheckTargets.ofPeers(names);
        Round round = lead(asker, CheckTargets.here(asker.name()), peers(names, managed, targets), dispatcher);
        // What a server asks itself is named so here, where no mark and no outage of it would say nothing.
        Map<String, CheckUnasked> why = new HashMap<>(unasked);
        managed.forEach((key, server) -> {
            if (MasterReach.onlyLooksAt(server)) {
                for (CheckTarget target : targets.getOrDefault(key, List.of())) {
                    if (!round.verdicts().containsKey(target.key())) {
                        why.put(target.key(), CheckUnasked.CHECKED_THERE);
                    }
                }
            }
        });
        unasked = Map.copyOf(why);
        return round;
    }

    /**
     * Leads one round as {@code leader}: the first pass asks each calm target in its turn and every other target of
     * every asker, the second pass every turn that did not answer; then the round is judged and counted.
     *
     * @param own   this server's own targets
     * @param peers the servers it manages that still send
     */
    public static @NonNull Round lead(@NonNull CheckAsker leader, @NonNull List<CheckTarget> own,
                                      @NonNull List<Peer> peers, @Nullable SiteDispatcher dispatcher) {
        long round = AskProofs.roundOf(Now.instant());
        CheckAsker asker = leader.proving(AskProofs.leading(round));
        List<Peer> ordered = new ArrayList<>(peers);
        ordered.sort(Comparator.comparing(Peer::name, String.CASE_INSENSITIVE_ORDER));
        // Every server of the round; those of them that ask what is not their own are the askers'.
        Askers names = Askers.of(asker.name(), ordered);
        List<String> servers = new ArrayList<>();
        servers.add(asker.name());
        List<CheckTarget> all = new ArrayList<>(own);
        for (Peer peer : ordered) {
            servers.add(peer.name());
            all.addAll(peer.targets());
        }
        Map<String, Integer> calmBefore = calm;
        Set<String> heardBefore = heardLast;
        Plan first = new Plan(asker.name());
        Map<String, String> turns = new LinkedHashMap<>();
        Set<String> fully = new HashSet<>();
        for (CheckTarget target : all) {
            CheckKind kind = CheckKinds.get(target.kind());
            if (kind == null) {
                continue;
            }
            if (target.askedByOwnerOnly() || !kind.asksOut()) {
                // Only its own server asks it, every round as before: a managed server adds its own in its answer.
                if (target.owner().equals(asker.name())) {
                    first.add(asker.name(), new Ask(target));
                }
                continue;
            }
            List<String> askers = names.of(target);
            List<String> inTurn = new ArrayList<>();
            for (String each : askers) {
                if (each.equals(asker.name()) || heardBefore == null || heardBefore.contains(each)) {
                    inTurn.add(each);
                }
            }
            if (inTurn.isEmpty() || calmBefore.getOrDefault(target.key(), 0) < CALM_AFTER) {
                for (String each : askers) {
                    first.add(each, new Ask(target));
                }
                first.self(target, servers);
                fully.add(target.key());
                continue;
            }
            int families = kind.perFamily() ? CheckFamily.values().length : 1;
            int turn = (int) Math.floorMod(round + target.key().hashCode(), (long) inTurn.size() * families);
            String chosen = inTurn.get(turn / families);
            first.add(chosen, new Ask(target, kind.perFamily() ? CheckFamily.values()[turn % families] : null, null));
            turns.put(target.key(), chosen);
        }
        Map<String, CheckRule.Sighting> heard = asked(asker, ordered, first, round, null);
        Plan second = new Plan(asker.name());
        Set<String> escalated = new LinkedHashSet<>();
        for (CheckTarget target : all) {
            String chosen = turns.get(target.key());
            CheckRule.Sighting sighting = chosen == null ? null : heard.get(chosen);
            Map<String, CheckAnswer> seen = sighting == null ? null : sighting.answers().get(target.key());
            if (chosen == null || seen != null
                    && seen.values().stream().anyMatch(CheckAnswer.Answered.class::isInstance)) {
                continue;
            }
            escalated.add(target.key());
            fully.add(target.key());
            boolean perFamily = CheckKinds.get(target.kind()).perFamily();
            for (String each : names.of(target)) {
                if (!each.equals(chosen)) {
                    second.add(each, new Ask(target));
                    continue;
                }
                Set<CheckFamily> rest = EnumSet.allOf(CheckFamily.class);
                if (seen != null) {
                    seen.forEach((token, answer) -> {
                        CheckFamily family = CheckFamily.forToken(token);
                        if (family != null && !(answer instanceof CheckAnswer.NotAsked)) {
                            rest.remove(family);
                        }
                    });
                }
                if (perFamily && !rest.isEmpty()) {
                    second.add(each, new Ask(target, null, rest));
                }
            }
            second.self(target, servers);
        }
        witnesses(second, heard, all, names, escalated);
        if (!second.isEmpty()) {
            Map<String, CheckRule.Sighting> again = asked(asker, ordered, second, round, heard.keySet());
            for (Map.Entry<String, CheckRule.Sighting> each : again.entrySet()) {
                heard.merge(each.getKey(), each.getValue(), CheckRounds::merged);
            }
        }
        Set<String> heardPeers = new HashSet<>(heard.keySet());
        heardPeers.remove(asker.name());
        heardLast = Set.copyOf(heardPeers);
        Round judged = judged(own, ordered, all, new ArrayList<>(heard.values()), dispatcher);
        Map<String, Integer> calmNow = new HashMap<>();
        for (CheckTarget target : all) {
            CheckRule.Verdict verdict = judged.verdicts().get(target.key());
            if (verdict != null && verdict.state() == CheckRule.State.ANSWERS) {
                int before = calmBefore.getOrDefault(target.key(), 0);
                calmNow.put(target.key(), fully.contains(target.key()) ? Math.min(before + 1, CALM_AFTER) : before);
            }
        }
        calm = Map.copyOf(calmNow);
        return judged;
    }

    /**
     * Adds to the second pass, for each asker that failed or will ask again over a family over which nothing it asked
     * from outside this round answered, one target that answered someone this round: over that family where one did,
     * else over the other. Without it, its failure could not count (THE ONE RULE wants another target to have
     * answered the asker over the same family), where an asker that asked everything had one.
     */
    private static void witnesses(@NonNull Plan second, @NonNull Map<String, CheckRule.Sighting> heard,
                                  @NonNull List<CheckTarget> all, @NonNull Askers names,
                                  @NonNull Set<String> escalated) {
        Map<String, Map<String, int[]>> tallies = CheckRule.tallies(new ArrayList<>(heard.values()));
        Map<String, List<CheckTarget>> answeredOver = new LinkedHashMap<>();
        List<CheckTarget> answeredSome = new ArrayList<>();
        for (CheckTarget target : all) {
            if (escalated.contains(target.key())) {
                continue;
            }
            Set<String> over = new LinkedHashSet<>();
            for (CheckRule.Sighting sighting : heard.values()) {
                if (!sighting.selfAsked().contains(target.key())) {
                    sighting.answers().getOrDefault(target.key(), Map.of()).forEach((family, answer) -> {
                        if (answer instanceof CheckAnswer.Answered) {
                            over.add(family);
                        }
                    });
                }
            }
            for (String family : over) {
                answeredOver.computeIfAbsent(family, any -> new ArrayList<>()).add(target);
            }
            if (!over.isEmpty() && CheckKinds.get(target.kind()).perFamily()) {
                answeredSome.add(target);
            }
        }
        for (String each : names.names()) {
            CheckRule.Sighting before = heard.get(each);
            if (before == null) {
                continue;
            }
            Set<String> over = new LinkedHashSet<>();
            for (Ask ask : second.asks(each)) {
                CheckTarget target = ask.target();
                if (!escalated.contains(target.key()) || target.siteId() != null && each.equals(target.owner())) {
                    continue;
                }
                if (!CheckKinds.get(target.kind()).perFamily()) {
                    over.add(CheckRule.ANY);
                    continue;
                }
                for (CheckFamily family : ask.families() == null ? EnumSet.allOf(CheckFamily.class)
                        : ask.families()) {
                    over.add(family.token());
                }
            }
            // A failure it heard in the first pass counts only once something else answered it over that family too.
            before.answers().forEach((key, seen) -> {
                if (!before.selfAsked().contains(key)) {
                    seen.forEach((family, answer) -> {
                        if (answer instanceof CheckAnswer.Failed) {
                            over.add(family);
                        }
                    });
                }
            });
            Map<String, int[]> tally = tallies.getOrDefault(each, Map.of());
            for (String family : over) {
                int[] counts = tally.get(family);
                if (counts != null && counts[1] > 0) {
                    continue;
                }
                Set<CheckTarget> candidates = new LinkedHashSet<>(answeredOver.getOrDefault(family, List.of()));
                if (!CheckRule.ANY.equals(family)) {
                    candidates.addAll(answeredSome);
                }
                for (CheckTarget witness : candidates) {
                    if (names.of(witness).contains(each)
                            && !before.answers().getOrDefault(witness.key(), Map.of()).containsKey(family)) {
                        CheckFamily asked = CheckFamily.forToken(family);
                        second.add(each, new Ask(witness, null, asked == null ? null : EnumSet.of(asked)));
                        break;
                    }
                }
            }
        }
    }

    /**
     * Runs one pass: this server asks its part here, each managed server its part over the call.
     *
     * @param heard the servers heard in the first pass, null for the first pass, in which every one is called
     * @return each asker's sighting by its name, this server's first; a server that was not heard is absent
     */
    private static @NonNull Map<String, CheckRule.Sighting> asked(@NonNull CheckAsker asker,
                                                                 @NonNull List<Peer> peers, @NonNull Plan plan,
                                                                 long round, @Nullable Set<String> heard) {
        Map<String, CheckRule.Sighting> sightings = new LinkedHashMap<>();
        List<Ask> own = plan.asks(asker.name());
        if (heard == null || !own.isEmpty()) {
            sightings.put(asker.name(), ask(asker, own));
        }
        Map<String, Map<String, Object>> bodies = new LinkedHashMap<>();
        for (Peer peer : peers) {
            List<Ask> theirs = plan.asks(peer.name());
            List<String> self = plan.selves(peer.name());
            if (heard != null && (!heard.contains(peer.name()) || theirs.isEmpty() && self.isEmpty())) {
                continue;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ask", CheckWire.asks(theirs));
            body.put("self", self);
            body.put("round", round);
            if (heard == null) {
                body.put("proof_keys", AskProofs.handed(round));
            } else {
                body.put("own", false);
            }
            bodies.put(peer.name(), body);
        }
        sightings.putAll(called(peers, bodies));
        return sightings;
    }

    /** @return the sightings of two passes of one asker as one; the second's answer of a family replaces the first's */
    private static CheckRule.@NonNull Sighting merged(CheckRule.@NonNull Sighting first,
                                                      CheckRule.@NonNull Sighting second) {
        Map<String, Map<String, CheckAnswer>> answers = new LinkedHashMap<>();
        first.answers().forEach((key, seen) -> answers.put(key, new LinkedHashMap<>(seen)));
        second.answers().forEach((key, seen) -> answers.computeIfAbsent(key, any -> new LinkedHashMap<>())
            .putAll(seen));
        Set<String> self = new LinkedHashSet<>(first.selfAsked());
        self.addAll(second.selfAsked());
        return new CheckRule.Sighting(first.asker(), Set.copyOf(self), answers);
    }

    /**
     * The servers that ask in this server's rounds, as a screen names them: its master first where it has one (which
     * leads them), itself, and the servers it manages that still send and are not kept to people. They take turns.
     *
     * @return their names, never empty
     */
    public static @NonNull List<String> askerNames() {
        List<String> askers = new ArrayList<>();
        Row master = leads() ? null : LinkedServers.master();
        if (master != null) {
            askers.add(String.valueOf((Object) master.get(LinkedServerModel.NAME)));
        }
        askers.add(LinkedServers.ownName());
        Map<String, String> names = new LinkedHashMap<>();
        managed(names).forEach((key, server) -> {
            if (!ServerSight.kept(server)) {
                askers.add(names.get(key));
            }
        });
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
     * @param names   each managed server's name, by its key
     * @param managed the servers this one manages that still send, by their key
     * @param targets each one's own targets, by its key
     * @return them as a round reaches them, without those that let this one only look: they lead a round of their own
     */
    private static @NonNull List<Peer> peers(@NonNull Map<String, String> names, @NonNull Map<String, Row> managed,
                                             @NonNull Map<String, List<CheckTarget>> targets) {
        List<Peer> peers = new ArrayList<>();
        for (Map.Entry<String, Row> server : managed.entrySet()) {
            Row row = server.getValue();
            if (MasterReach.onlyLooksAt(row)) {
                continue;
            }
            peers.add(new Peer(names.get(server.getKey()), targets.getOrDefault(server.getKey(), List.of()),
                !ServerSight.kept(row),
                body -> OutsideAsks.ask(row, body)));
        }
        return peers;
    }

    /**
     * Judges a round from its sightings, moves this server's own outages on, hands each managed server its verdicts
     * and counts the round: the half of {@link #lead} after every asker was heard.
     */
    static @NonNull Round judged(@NonNull List<CheckTarget> own, @NonNull List<Peer> peers,
                                 @NonNull List<CheckTarget> all, @NonNull List<CheckRule.Sighting> sightings,
                                 @Nullable SiteDispatcher dispatcher) {
        Map<String, Map<String, int[]>> tallies = CheckRule.tallies(sightings);
        Map<String, Set<String>> blindOver = CheckRule.blind(tallies);
        Set<String> wasBlind = blind;
        Set<String> blindNow = new LinkedHashSet<>();
        for (CheckRule.Sighting sighting : sightings) {
            Set<String> over = blindOver.get(sighting.asker());
            boolean sawOut = false;
            for (int[] counts : tallies.getOrDefault(sighting.asker(), Map.of()).values()) {
                sawOut |= counts[1] > 0;
            }
            if (over != null && !over.isEmpty() && over.size() == askedFamilies(sighting).size()) {
                blindNow.add(sighting.asker());
            } else if (!sawOut && wasBlind.contains(sighting.asker())) {
                // An asker asked too little this round to tell (its turn did not come): what it was, it still is.
                blindNow.add(sighting.asker());
            }
        }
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
        for (Peer peer : peers) {
            String name = peer.name();
            List<CheckRule.Verdict> theirs = verdictsOf(peer.targets(), verdicts);
            boolean blindChanged = blindNow.contains(name) || wasBlind.contains(name);
            if (!theirs.isEmpty() || blindChanged) {
                // The facts of the round that concern it ride the verdicts' own call: its own targets' reasons for
                // not being asked, and whether it is itself blind, so its own panel says both.
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("verdicts", CheckWire.verdicts(theirs));
                Map<String, Object> why = new LinkedHashMap<>();
                for (CheckTarget target : peer.targets()) {
                    CheckUnasked reason = unaskedNow.get(target.key());
                    if (reason != null) {
                        why.put(target.key(), reason.token());
                    }
                }
                body.put("unasked", why);
                body.put("blind", blindNow.contains(name));
                peer.call().ask(body);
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
     * what it is asked (see {@link #asks}).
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
        long round = AskProofs.roundOf(Now.instant());
        boolean leads = leads();
        CheckAsker asker = new CheckAsker(LinkedServers.ownName(), CheckAsker.ownFamilies(),
            CheckAsker.Listener.of(proxy)).proving(leads ? AskProofs.leading(round) : AskProofs.told(round, null));
        Map<String, String> managedNames = new LinkedHashMap<>();
        List<Peer> peers = leads ? peers(managedNames, managed(managedNames), Map.of()) : List.of();
        List<CheckRule.Sighting> sightings = new ArrayList<>();
        CheckRule.Sighting own = ask(asker, List.of(new Ask(target)));
        if (!own.answers().isEmpty()) {
            sightings.add(own);
        }
        List<String> askers = target.askedByOwnerOnly() ? List.of()
            : Askers.of(asker.name(), peers).of(target);
        Map<String, Map<String, Object>> bodies = new LinkedHashMap<>();
        for (Peer peer : peers) {
            if (askers.contains(peer.name())) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ask", CheckWire.targets(List.of(target)));
                body.put("own", false);
                body.put("round", round);
                body.put("proof_keys", AskProofs.handed(round));
                bodies.put(peer.name(), body);
            }
        }
        sightings.addAll(called(peers, bodies).values());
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
        return asks(body, asker, own);
    }

    /**
     * The asking half of the {@code ask} call: what the master listed, each over its turn or families; the own
     * addresses it names under {@code self} at this server's own listener (every one, from a master that names none);
     * and, unless {@code own} is false, its own things only it can ask. Its asks of the cluster's own addresses prove
     * themselves with the round's key the master handed.
     *
     * @param own this server's own targets
     * @return the answer's body: what it saw
     */
    public static @NonNull Map<String, Object> asks(@NonNull Map<String, Object> body, @NonNull CheckAsker asker,
                                                    @NonNull List<CheckTarget> own) {
        CheckAsker proving = asker.proving(AskProofs.told(body.get("round"), body.get("proof_keys")));
        List<Ask> asks = new ArrayList<>(CheckWire.asksOf(body.get("ask")));
        boolean round = !Boolean.FALSE.equals(body.get("own"));
        Set<String> self = null;
        if (body.get("self") instanceof List<?> keys) {
            self = new HashSet<>();
            for (Object key : keys) {
                if (key instanceof String text) {
                    self.add(text);
                }
            }
        }
        for (CheckTarget target : own) {
            boolean asked = target.askedByOwnerOnly() ? round
                : self != null ? self.contains(target.key()) : round && proving.asksItself(target);
            if (asked) {
                asks.add(new Ask(target));
            }
        }
        return CheckWire.sighting(ask(proving, asks));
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
     * Asks every target of the pass this asker may ask: its own addresses at its own listener, a thing only its owner
     * asks only when it is that owner, a kind asked per family over its turn, its families or every family it has.
     * What reached this server (a report) is judged as asked of itself: its answer never depends on seeing out, so
     * the rule takes it as said.
     */
    static CheckRule.@NonNull Sighting ask(@NonNull CheckAsker asker, @NonNull List<Ask> asks) {
        Map<String, Map<String, CheckAnswer>> answers = new ConcurrentHashMap<>();
        Set<String> self = ConcurrentHashMap.newKeySet();
        List<CompletableFuture<Void>> jobs = new ArrayList<>();
        for (Ask each : asks) {
            CheckTarget target = each.target();
            CheckKind kind = CheckKinds.get(target.kind());
            boolean owner = asker.name().equals(target.owner());
            if (kind == null || (target.askedByOwnerOnly() && !owner) || !target.askedBy(asker.name())
                    || answers.containsKey(target.key())) {
                continue;
            }
            Map<String, CheckAnswer> seen = new ConcurrentHashMap<>();
            if (asker.asksItself(target) || !kind.asksOut()) {
                self.add(target.key());
                jobs.add(job(() -> seen.put(CheckRule.ANY, kind.ask(target, null, asker))));
            } else if (target.siteId() != null && owner) {
                // Its own address with no listener to ask it at: nothing to say.
                continue;
            } else if (kind.perFamily() && each.turn() != null) {
                jobs.add(job(() -> inTurn(kind, target, each.turn(), asker, seen)));
            } else if (kind.perFamily()) {
                for (CheckFamily family : asker.families()) {
                    if (each.families() == null || each.families().contains(family)) {
                        jobs.add(job(() -> seen.put(family.token(), kind.ask(target, family, asker))));
                    }
                }
            } else {
                jobs.add(job(() -> seen.put(CheckRule.ANY, kind.ask(target, null, asker))));
            }
            answers.put(target.key(), seen);
        }
        for (CompletableFuture<Void> job : jobs) {
            job.join();
        }
        return new CheckRule.Sighting(asker.name(), Set.copyOf(self), new LinkedHashMap<>(answers));
    }

    /**
     * Asks over the family whose turn it is, or over the next one the asker has when the name has no address of it;
     * when the name has an address of none, says so over the last family tried.
     */
    private static void inTurn(@NonNull CheckKind kind, @NonNull CheckTarget target, @NonNull CheckFamily turn,
                               @NonNull CheckAsker asker, @NonNull Map<String, CheckAnswer> seen) {
        CheckFamily[] families = CheckFamily.values();
        CheckFamily tried = null;
        for (int i = 0; i < families.length; i++) {
            CheckFamily family = families[(turn.ordinal() + i) % families.length];
            if (!asker.has(family)) {
                continue;
            }
            CheckAnswer answer = kind.ask(target, family, asker);
            if (!(answer instanceof CheckAnswer.NotAsked notAsked) || notAsked.why() != null) {
                seen.put(family.token(), answer);
                return;
            }
            tried = family;
        }
        if (tried != null) {
            seen.put(tried.token(), CheckAnswer.NOT_ASKED);
        }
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

    /** @return what each managed server with a body saw, called at the same time; one not heard is absent */
    private static @NonNull Map<String, CheckRule.Sighting> called(@NonNull List<Peer> peers,
                                                                  @NonNull Map<String, Map<String, Object>> bodies) {
        Map<String, CompletableFuture<CheckRule.Sighting>> calls = new LinkedHashMap<>();
        for (Peer peer : peers) {
            Map<String, Object> body = bodies.get(peer.name());
            if (body == null) {
                continue;
            }
            try {
                calls.put(peer.name(), ASKS.get().callAsync(() -> {
                    Map<String, Object> answer = peer.call().ask(body);
                    return answer == null ? null : CheckWire.sightingOf(answer);
                }).exceptionally(failed -> null));
            } catch (IllegalStateException stopping) {
                break;
            }
        }
        Map<String, CheckRule.Sighting> sightings = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<CheckRule.Sighting>> call : calls.entrySet()) {
            CheckRule.Sighting sighting = call.getValue().join();
            if (sighting != null) {
                sightings.put(call.getKey(), sighting);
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

    /** What each asker asks in one pass, and which own addresses each managed server asks of itself. */
    private static final class Plan {

        private final @NonNull String leader;
        private final Map<String, Map<String, Ask>> asks = new LinkedHashMap<>();
        private final Map<String, Set<String>> selves = new LinkedHashMap<>();

        Plan(@NonNull String leader) {
            this.leader = leader;
        }

        /** Adds an ask; a second ask of the same target by the same asker joins the first. */
        void add(@NonNull String asker, @NonNull Ask ask) {
            this.asks.computeIfAbsent(asker, any -> new LinkedHashMap<>()).merge(ask.target().key(), ask, Ask::with);
        }

        /** Has the target's own server ask it of itself, where it is an own address of an asking server. */
        void self(@NonNull CheckTarget target, @NonNull List<String> names) {
            if (target.siteId() == null || !names.contains(target.owner())) {
                return;
            }
            if (target.owner().equals(this.leader)) {
                this.add(this.leader, new Ask(target));
            } else {
                this.selves.computeIfAbsent(target.owner(), any -> new LinkedHashSet<>()).add(target.key());
            }
        }

        @NonNull List<Ask> asks(@NonNull String asker) {
            return new ArrayList<>(this.asks.getOrDefault(asker, Map.of()).values());
        }

        @NonNull List<String> selves(@NonNull String asker) {
            return new ArrayList<>(this.selves.getOrDefault(asker, Set.of()));
        }

        /** @return whether nobody asks anything in this pass */
        boolean isEmpty() {
            return this.asks.isEmpty() && this.selves.isEmpty();
        }
    }
}
