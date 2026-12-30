package be.elevenways.hohenheim.server.security;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * How the sites here answered each address, whatever any ban rule makes of it: what tells an attacker from a visitor
 * one of our own rules is wrong about, so only bans of the second kind need the hourly budget
 * ({@link BanService#attackerBan}).
 *
 * AIDEV-NOTE: only what was answered is read, never a signal or a score, since a faulty rule would vouch for itself.
 * Measured over eight days of one server's log (2026-12-30): 497 of its 620 bans over what only a program does were of
 * an address refused eight different things and never answered well enough to weigh against that, in the worst hour all
 * but seven; rules broken on purpose (every script, every unknown path or every page an attack) reached 1 to 5 of the 45
 * to 205 ordinary addresses they would have banned. With no name served at all they would reach most first visits, so
 * nobody is judged while no site answers anybody. A renamed site's open pages keep asking for many paths, so an address
 * that got a good answer before is never called an attacker here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AnsweredVisitors {

    public static final AnsweredVisitors INSTANCE = new AnsweredVisitors(Now::millis);

    /** How many addresses are remembered at once, at some 0.4 KB each. */
    static final int MAX_ACTORS = 20_000;

    /** What a full memory is brought back to: the addresses answered longest ago go. */
    private static final int KEPT_ACTORS = MAX_ACTORS / 10 * 9;

    /** How many of an address's last answers are weighed. */
    private static final int LAST_ANSWERS = 32;

    /** How many different things an attacker was refused at least; a person at a broken site asks for a few again. */
    static final int DIFFERENT_THINGS = 8;

    /** How far back the memory reaches before an address may be called one that never got a good answer. */
    static final Duration REMEMBERS = Duration.ofHours(1);

    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Answers> actors = new ConcurrentHashMap<>();

    /** Since when nothing was forgotten: the start, or the last answer to an address a full memory dropped. */
    private final AtomicLong completeSince;

    /** The last good answer, and the last one to another address than that. */
    private volatile @Nullable Good last;
    private volatile @Nullable Good lastToAnother;

    private record Good(@NonNull String actor, long at) {
    }

    /** One address's last answers, a slot each: when, and which thing it was refused (0 for a good answer). */
    private static final class Answers {

        private final long[] at = new long[LAST_ANSWERS];
        private final int[] refused = new int[LAST_ANSWERS];
        private int next;
        private long firstGood = Long.MAX_VALUE;
        private volatile long touched;

        private synchronized void add(long now, int thing) {
            this.at[this.next] = now;
            this.refused[this.next] = thing;
            this.next = (this.next + 1) % LAST_ANSWERS;
            if (thing == 0) {
                this.firstGood = Math.min(this.firstGood, now);
            }
            this.touched = now;
        }

        private synchronized boolean gotSomething() {
            return this.firstGood != Long.MAX_VALUE;
        }

        /** @return whether what it was refused since then outweighs its good answers, and it got none before then */
        private synchronized boolean onlyRefusedSince(long since) {
            if (this.firstGood <= since) {
                return false;
            }
            int good = 0;
            int[] things = new int[LAST_ANSWERS];
            int refusals = 0;
            for (int i = 0; i < LAST_ANSWERS; i++) {
                if (this.at[i] <= since) {
                    continue;
                }
                if (this.refused[i] == 0) {
                    good++;
                } else {
                    things[refusals++] = this.refused[i];
                }
            }
            long different = Arrays.stream(things, 0, refusals).distinct().count();
            return different >= DIFFERENT_THINGS && different >= 2L * good;
        }
    }

    AnsweredVisitors(@NonNull LongSupplier clock) {
        this.clock = clock;
        this.completeSince = new AtomicLong(clock.getAsLong());
    }

    /** Keeps that a site gave the address what it asked for. */
    public void served(@NonNull String ip) {
        String actor = ProtectedVisitors.keyOf(ip);
        if (actor == null) {
            return;
        }
        long now = this.clock.getAsLong();
        this.answersOf(actor).add(now, 0);
        Good before = this.last;
        if (before != null && !before.actor().equals(actor)) {
            this.lastToAnother = before;
        }
        this.last = new Good(actor, now);
        this.forgetTheQuiet();
    }

    /** @return whether a site gave the address something as far as is remembered; true too while that is no hour yet */
    public boolean everServed(@NonNull String ip) {
        String actor = ProtectedVisitors.keyOf(ip);
        Answers answers = actor == null ? null : this.actors.get(actor);
        return this.completeSince.get() > this.clock.getAsLong() - REMEMBERS.toMillis()
            || answers != null && answers.gotSomething();
    }

    /** Keeps that the address was refused a path at a name, or that nothing serves the name. */
    public void refused(@NonNull String ip, @NonNull String hostname, @NonNull String path) {
        String actor = ProtectedVisitors.keyOf(ip);
        if (actor != null) {
            int thing = 31 * hostname.hashCode() + path.hashCode();
            this.answersOf(actor).add(this.clock.getAsLong(), thing == 0 ? 1 : thing);
            this.forgetTheQuiet();
        }
    }

    /**
     * Whether the address did nothing here but ask for what it was refused, over many different things.
     *
     * AIDEV-NOTE: false wherever that is not established: while the memory is shorter than {@link #REMEMBERS} (a start,
     * or a flood of addresses that filled it), and while no other address got a good answer inside the window, as when no
     * site is served at all and every visitor looks like this.
     *
     * @param window how long ago what it is about to be banned over began at most
     */
    boolean onlyAttacked(@NonNull String ip, @NonNull Duration window) {
        String actor = BanService.normalizeBanTarget(ip);
        Answers answers = actor == null ? null : this.actors.get(actor);
        long now = this.clock.getAsLong();
        long since = now - window.toMillis();
        return answers != null && this.completeSince.get() <= now - REMEMBERS.toMillis()
            && this.othersServedSince(actor, since) && answers.onlyRefusedSince(since);
    }

    private boolean othersServedSince(@NonNull String actor, long since) {
        Good newest = this.last;
        Good other = newest != null && newest.actor().equals(actor) ? this.lastToAnother : newest;
        return other != null && !other.actor().equals(actor) && other.at() > since;
    }

    private @NonNull Answers answersOf(@NonNull String actor) {
        return this.actors.computeIfAbsent(actor, key -> new Answers());
    }

    private void forgetTheQuiet() {
        if (this.actors.size() <= MAX_ACTORS) {
            return;
        }
        synchronized (this) {
            // Read once: an address answered while the list is sorted would break its order.
            record Quiet(String actor, long since) {
            }
            List<Quiet> quiet = new ArrayList<>(this.actors.size());
            this.actors.forEach((actor, answers) -> quiet.add(new Quiet(actor, answers.touched)));
            quiet.sort(Comparator.comparingLong(Quiet::since));
            for (Quiet oldest : quiet.subList(0, Math.max(0, quiet.size() - KEPT_ACTORS))) {
                this.actors.remove(oldest.actor());
                this.completeSince.accumulateAndGet(oldest.since(), Math::max);
            }
        }
    }

    /** Forgets every answer and takes the memory to reach back to a moment, for tests. */
    public void resetForTests(long completeSince) {
        this.actors.clear();
        this.last = null;
        this.lastToAnother = null;
        this.completeSince.set(completeSince);
    }
}
