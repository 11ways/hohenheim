package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.cms.AppStates;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckKind;
import be.elevenways.hohenheim.server.outside.CheckKinds;
import be.elevenways.hohenheim.server.outside.CheckRule;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.sitetype.SiteAvailability;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The outage watch of the sites apps serve: one "stopped answering" alert when an app that was seen answering has not
 * answered for {@link Alerts#DOWN_AFTER}, and one "answers again" alert once it answered two sweeps in a row.
 *
 * AIDEV-NOTE: the state is one {@link SiteOutageModel} row per site, so a restarted controller repeats nothing and a
 * second sweeper over the same database sends nothing twice: up_seen_at (the observed up an outage needs, the row's
 * first reading; inside an alerted outage the first answer after it), down_since (the first down reading) and
 * down_alerted_at (the once-only latch). No row is a site never seen answering. Every write is one hook-free
 * statement on that table, never on the site: no route reload, no recorded change, nothing a site save can write back
 * over; a write a stale reading could get wrong is guarded by the state it was read with. A STOPPED reading never
 * starts or advances an outage but keeps an alerted one open, because a crash's automatic restart passes through
 * stopped, and so does a stop that a start follows: an alerted outage they fix still sends "answers again", and a crash
 * whose restart is refused still alerts. A Restart never writes stopped; its gap reads as the app does. An UNKNOWN
 * reading (a deploy or start under way, no dial evidence yet) is no evidence either way: it
 * neither breaks a down run nor a run of answers, and the time keeps counting. "Two sweeps in a row" means two UP
 * readings with no DOWN reading between them. Only an UP reading, or the site leaving the watch (switched off,
 * trashed, its upstream no longer an app, its app never deployed), ends an alerted outage; leaving the watch deletes
 * the row silently.
 *
 * AIDEV-NOTE: delivery is AT MOST ONCE. The compare-and-set commits before {@link Alerts#trySend} queues the message,
 * the release engine's alert shape: a crash or a queueing failure between the two loses that one message and never
 * repeats it. One transaction around both would hold a write lock across an inline delivery.
 *
 * AIDEV-NOTE: a site is the unit, so an app with two sites sends one message per site; the message names the app,
 * and the address too when the app serves more than one site, so two sites of one app never read the same. Two
 * proxies over one database read their own dispatcher and may disagree; the latches keep each message single, out of
 * scope beyond that.
 * AIDEV-NOTE: a SECOND reading feeds the same latch ({@link #outside}): what a round of checks from outside judged
 * of an own address or a watched thing (CheckRule), one open row per address or thing beside the site's inside one,
 * the same two events, and the outside alert only for the gap: an address whose app's inside reading is not UP is
 * left to the inside reading, so an app that is down, stopped or deploying alerts once, as before. A told outage is
 * CLOSED when it ends (ended_at, its open key given up) and a fresh open row takes its place, so site_outages is the
 * history of outages; a long one reminds once, a day in (reminded_at), and a rise from one family failing to nothing
 * answering alerts once more.
 *
 * AIDEV-NOTE: each hostname of a site is judged and latched on its own, but a round tells per ADDRESS ({@link #tell}):
 * the names of one site that turned the same way for the same reason are one alert naming them all. Asks are spread
 * over a round, so one outage reaches its names up to a round apart: an alert also names the site's names that fail
 * alike but are not due yet and latches them AS TOLD in that moment ({@link #latched}), so what an alert named has
 * its own rise, reminder and "again" like any told outage. A name is latched only by being named: never mark one as
 * covered and leave its latch for later, or a rise or an answer in between is told to nobody. A name that answered
 * twice waits for a told sibling whose first answer just came, at most {@link Alerts#DOWN_AFTER}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteOutages {

    private SiteOutages() {
    }

    /**
     * What one sweep read: the watched sites, their apps, their readings and every stored outage row.
     *
     * @param outages outage row by site id, sites outside the watch included
     */
    public record Observation(@NonNull List<Row> sites, @NonNull Map<Integer, Row> applications,
                              @NonNull Map<Integer, SiteAvailability> readings, @NonNull Map<Integer, Row> outages) {
    }

    /**
     * Read every watched site, then act on what was read.
     *
     * @param dispatcher the running proxy's dispatcher, whose verdict the readings take; null where none runs
     */
    public static void sweep(@Nullable SiteDispatcher dispatcher) {
        act(observe(dispatcher));
    }

    /**
     * Read the enabled, untrashed sites whose upstream is an app, in six queries whatever their number: the sites,
     * the outage rows, their apps, the apps' serving releases and the two reads of deploys under way.
     *
     * @param dispatcher as {@link #sweep} takes it
     */
    public static @NonNull Observation observe(@Nullable SiteDispatcher dispatcher) {
        List<Row> sites = Models.get(SiteModel.class).find()
            .where(SiteModel.UPSTREAM_KIND.eq(InstanceUpstreamKind.ID.toString()))
            .where(SiteModel.INSTANCE_ID.isNotNull())
            .where(SiteModel.ENABLED.eq(true))
            .all();
        Map<Integer, Row> outages = new LinkedHashMap<>();
        for (Row outage : Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.OPEN_KEY.startsWith(INSIDE)).all()) {
            outages.put(outage.get(SiteOutageModel.SITE_ID), outage);
        }
        Map<Integer, Row> applications = SiteAvailability.applicationsOf(sites);
        return new Observation(sites, applications, SiteAvailability.of(sites, applications, dispatcher), outages);
    }

    /**
     * Move each watched site's outage on by its reading, then forget the outage of every site the watch no longer
     * reads; in steady state nothing is written.
     */
    public static void act(@NonNull Observation observation) {
        Instant now = Now.instant();
        Map<Integer, Integer> sitesPerApp = new HashMap<>();
        for (Row site : observation.sites()) {
            Integer siteId = site.get(SiteModel.ID);
            if (observation.readings().containsKey(siteId)) {
                sitesPerApp.merge(site.get(SiteModel.INSTANCE_ID), 1, Integer::sum);
            }
        }
        Map<Integer, Row> unwatched = new HashMap<>(observation.outages());
        for (Row site : observation.sites()) {
            Integer siteId = site.get(SiteModel.ID);
            SiteAvailability reading = observation.readings().get(siteId);
            if (reading == null) {
                continue;
            }
            unwatched.remove(siteId);
            Integer applicationId = site.get(SiteModel.INSTANCE_ID);
            Row application = observation.applications().get(applicationId);
            try {
                step(site, observation.outages().get(siteId), application, reading,
                    sitesPerApp.getOrDefault(applicationId, 1) > 1, now);
            } catch (RuntimeException failed) {
                // One site must never end the sweep for the rest.
                Blast.log("SITE OUTAGES: could not judge site", siteId, "-", failed.getMessage());
            }
        }
        forget(new ArrayList<>(unwatched.values()));
    }

    /** One site's move, by its reading and the outage row it was read with (null: never seen answering). */
    private static void step(@NonNull Row site, @Nullable Row outage, @NonNull Row application,
                             @NonNull SiteAvailability reading, boolean named, @NonNull Instant now) {
        Instant upSeen = outage == null ? null : outage.get(SiteOutageModel.UP_SEEN_AT);
        Instant downSince = outage == null ? null : outage.get(SiteOutageModel.DOWN_SINCE);
        Instant alerted = outage == null ? null : outage.get(SiteOutageModel.DOWN_ALERTED_AT);
        switch (reading) {
            case NOT_DEPLOYED -> {
                if (outage != null) {
                    forget(List.of(outage));
                }
            }
            case STOPPED -> {
                if (outage != null && alerted == null && downSince != null) {
                    unalerted(outage).assign(SiteOutageModel.DOWN_SINCE, null).updateAll();
                }
            }
            case UNKNOWN -> {
            }
            case UP -> {
                if (outage == null) {
                    seenAnswering(site, now);
                } else if (alerted != null) {
                    answered(site, outage, application, named, upSeen, downSince, now);
                } else if (downSince != null) {
                    unalerted(outage).assign(SiteOutageModel.DOWN_SINCE, null).updateAll();
                }
            }
            case DOWN -> {
                if (outage == null || upSeen == null) {
                    return;
                }
                if (downSince == null) {
                    unalerted(outage).and(SiteOutageModel.DOWN_SINCE.isNull())
                        .assign(SiteOutageModel.DOWN_SINCE, now).updateAll();
                } else if (alerted != null) {
                    // A down reading breaks a run of answers inside an alerted outage: it starts over.
                    if (upSeen.isAfter(downSince)) {
                        asRead(outage).assign(SiteOutageModel.UP_SEEN_AT, downSince).updateAll();
                    }
                } else if (Duration.between(downSince, now).compareTo(Alerts.DOWN_AFTER) >= 0) {
                    stoppedAnswering(site, outage, application, named, downSince, now);
                }
            }
        }
    }

    /** The first UP reading of a site: its row, inserted once whoever else read the same. */
    private static void seenAnswering(@NonNull Row site, @NonNull Instant now) {
        opened(INSIDE + site.get(SiteModel.ID), site.get(SiteModel.ID), null, null, now, null);
    }

    /**
     * Inserts the open row of a key, once whoever else read the same, seen answering at {@code upSeen}.
     *
     * @param reported when a report-in thing last reported, carried over from the row it follows; null for none
     */
    private static void opened(@NonNull String key, @Nullable Integer siteId, @Nullable UUID thing,
                               @Nullable String address, @NonNull Instant upSeen, @Nullable Instant reported) {
        SiteOutageModel outages = Models.get(SiteOutageModel.class);
        Row outage = outages.createEmptyRow();
        outage.set(SiteOutageModel.OPEN_KEY, key);
        outage.set(SiteOutageModel.SITE_ID, siteId);
        outage.set(SiteOutageModel.WATCHED_THING_ID, thing);
        outage.set(SiteOutageModel.ADDRESS, address);
        outage.set(SiteOutageModel.UP_SEEN_AT, upSeen);
        outage.set(SiteOutageModel.REPORTED_AT, reported);
        outages.insertAllIfAbsent(List.of(outage), SiteOutageModel.OPEN_KEY);
    }

    /**
     * Closes a told outage that ended and opens its key again, seen answering: the closed row is its history. A
     * report-in thing's last report moves to the new open row, so a silence right after it is noticed.
     *
     * AIDEV-NOTE: an outage ends when it was first seen answering again ({@code endedAt}, the run's first answering
     * round), never at the round that confirms it: the alert's duration, the Outages table and the figures all read
     * that one moment.
     *
     * @return whether this sweeper closed it; another one did when not
     */
    private static boolean closed(@NonNull Row outage, @NonNull Instant endedAt, @NonNull Instant now) {
        String key = outage.get(SiteOutageModel.OPEN_KEY);
        if (key == null) {
            return false;
        }
        boolean[] won = {false};
        // Both or neither: a key closed and not opened again is one never seen answering, whose next outage nobody
        // would be told of. Undone, the next answering round closes it.
        outages().withTransaction(transaction -> {
            // Only an open row closes: a second sweeper that read it open before the first closed it finds it ended.
            won[0] = asRead(outage).and(SiteOutageModel.ENDED_AT.isNull()).assign(SiteOutageModel.ENDED_AT, endedAt)
                .assign(SiteOutageModel.OPEN_KEY, null).updateAll() > 0;
            if (won[0]) {
                opened(key, outage.get(SiteOutageModel.SITE_ID), outage.get(SiteOutageModel.WATCHED_THING_ID),
                    outage.get(SiteOutageModel.ADDRESS), now, outage.get(SiteOutageModel.REPORTED_AT));
            }
        });
        return won[0];
    }

    /** An UP reading inside an alerted outage: the first one starts a run, the second in a row ends the outage. */
    private static void answered(@NonNull Row site, @NonNull Row outage, @NonNull Row application, boolean named,
                                 @Nullable Instant upSeen, @Nullable Instant downSince, @NonNull Instant now) {
        if (downSince == null || upSeen == null || !upSeen.isAfter(downSince)) {
            asRead(outage).assign(SiteOutageModel.UP_SEEN_AT, now).updateAll();
            return;
        }
        if (!closed(outage, upSeen, now)) {
            return;
        }
        // The app's verdict on its master's Apps list turned with it: tell the master once this commits, not at its
        // minute check.
        SharedStates.changed(AppStates.KIND, outages());
        String name = nameOf(application);
        Microcopy subject = named
            ? HohenheimMicrocopy.ALERT.of("site_recovered_subject_at").withArg("name", name)
                .withArg("address", addressOf(site))
            : HohenheimMicrocopy.ALERT.of("site_recovered_subject").withArg("name", name);
        Alerts.trySend(NotificationEvents.SITE_RECOVERED, Alerts.about(SiteModel.MODEL_ID, site.get(SiteModel.ID)),
            subject, HohenheimMicrocopy.ALERT.of("site_recovered_body")
                .withArg("duration", Duration.between(downSince, upSeen)));
    }

    /** A site down for {@link Alerts#DOWN_AFTER}: the latch is taken once, and only its taker sends. */
    private static void stoppedAnswering(@NonNull Row site, @NonNull Row outage, @NonNull Row application,
                                         boolean named, @NonNull Instant downSince, @NonNull Instant now) {
        int won = asRead(outage).assign(SiteOutageModel.DOWN_ALERTED_AT, now).updateAll();
        if (won == 0) {
            return;
        }
        SharedStates.changed(AppStates.KIND, outages());
        int applicationId = application.get(InstanceModel.ID);
        Microcopy detail = ApplicationUpstreams.resolve(applicationId).upstream() == null
            ? HohenheimMicrocopy.ALERT.of("site_down_nothing_serving")
            : HohenheimMicrocopy.ALERT.of("site_down_refused");
        String name = nameOf(application);
        Microcopy subject = named
            ? HohenheimMicrocopy.ALERT.of("site_down_subject_at").withArg("name", name)
                .withArg("address", addressOf(site))
            : HohenheimMicrocopy.ALERT.of("site_down_subject").withArg("name", name);
        Alerts.trySend(NotificationEvents.SITE_DOWN, Alerts.about(SiteModel.MODEL_ID, site.get(SiteModel.ID)), subject,
            HohenheimMicrocopy.ALERT.of("site_down_body").withArg("name", name).withArg("since", downSince)
                .withArg("detail", detail));
    }

    private static @NonNull String nameOf(@NonNull Row application) {
        return String.valueOf((Object) application.get(InstanceModel.NAME));
    }

    /** @return the site's first address, its path after it, or the site's name while it has none */
    private static @NonNull String addressOf(@NonNull Row site) {
        Row domain = Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID)))
            .orderBy(SiteDomainModel.ID, SortOrder.ASC)
            .first();
        if (domain == null) {
            return String.valueOf((Object) site.get(SiteModel.NAME));
        }
        String path = domain.get(SiteDomainModel.PATH);
        return domain.get(SiteDomainModel.HOSTNAME) + (path == null || path.isBlank() ? "" : path);
    }

    /** Delete these outage rows, silently, in one statement; none is no statement. */
    private static void forget(@NonNull List<Row> outages) {
        if (outages.isEmpty()) {
            return;
        }
        List<Integer> ids = new ArrayList<>(outages.size());
        for (Row outage : outages) {
            ids.add(outage.get(SiteOutageModel.ID));
        }
        Models.get(SiteOutageModel.class).find().where(SiteOutageModel.ID.in(ids)).delete();
    }

    /** The one-row update every move of a stored outage starts from. */
    private static @NonNull QueryBuilder<Row> write(@NonNull Row outage) {
        return Models.get(SiteOutageModel.class).find().where(SiteOutageModel.ID.eq(outage.get(SiteOutageModel.ID)));
    }

    /** {@link #write} of an outage that is not alerted, so a stale reading never clears an alerted one. */
    private static @NonNull QueryBuilder<Row> unalerted(@NonNull Row outage) {
        return write(outage).and(SiteOutageModel.DOWN_ALERTED_AT.isNull());
    }

    /** @return the datasource the outage latches are written in, whose commit tells the master of the turn */
    private static @NonNull Datasource outages() {
        return Models.get(SiteOutageModel.class).getResolvedDatasource();
    }

    /**
     * {@link #write} of an outage still exactly as it was read, so a second sweeper acting on a stale reading moves
     * nothing another one moved meanwhile: the compare-and-set of every move a stale reading could get wrong.
     */
    private static @NonNull QueryBuilder<Row> asRead(@NonNull Row outage) {
        return write(outage).and(SiteOutageModel.UP_SEEN_AT.asRead(outage))
            .and(SiteOutageModel.DOWN_SINCE.asRead(outage)).and(SiteOutageModel.DOWN_ALERTED_AT.asRead(outage));
    }

    // --- The second reading: checks from outside ---

    /** The prefix of the open key of a site's inside reading. */
    private static final String INSIDE = "site:";

    /** How long an outage lasts before its one reminder. */
    public static final Duration REMIND_AFTER = Duration.ofDays(1);

    /**
     * Moves the outage of each of this server's own targets on by the round's verdict of it, in a fixed number of
     * statements whatever their number (the open rows; the sites, apps and their readings for the gap rule), plus one
     * write per target whose state turned.
     *
     * @param own        this server's own targets of the round
     * @param verdicts   the round's verdicts; one of a target not among {@code own} is ignored
     * @param dispatcher the running proxy's dispatcher, whose verdict an app site's inside reading takes
     */
    public static void outside(@NonNull List<CheckTarget> own, @NonNull List<CheckRule.Verdict> verdicts,
                               @Nullable SiteDispatcher dispatcher) {
        Instant now = Now.instant();
        Map<String, CheckTarget> targets = new HashMap<>();
        List<Integer> siteIds = new ArrayList<>();
        for (CheckTarget target : own) {
            targets.put(target.key(), target);
            if (target.siteId() != null) {
                siteIds.add(target.siteId());
            }
        }
        Map<String, Row> open = new HashMap<>();
        for (Row outage : Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.OPEN_KEY.isNotNull()).all()) {
            open.put(outage.get(SiteOutageModel.OPEN_KEY), outage);
        }
        Map<Integer, SiteAvailability> inside = Map.of();
        if (!siteIds.isEmpty()) {
            List<Row> sites = Models.get(SiteModel.class).find().where(SiteModel.ID.in(siteIds)).all();
            inside = SiteAvailability.of(sites, SiteAvailability.applicationsOf(sites), dispatcher);
        }
        Turned turned = new Turned(new ArrayList<>(), new ArrayList<>(), new HashSet<>());
        for (CheckRule.Verdict verdict : verdicts) {
            CheckTarget target = targets.get(verdict.key());
            if (target == null) {
                continue;
            }
            // The gap rule: an app that is not up inside is its inside reading's to tell, once.
            SiteAvailability reading = target.siteId() == null ? null : inside.get(target.siteId());
            if (reading != null && reading != SiteAvailability.UP) {
                continue;
            }
            try {
                outsideStep(target, open.get(target.key()), verdict, now, turned);
            } catch (RuntimeException failed) {
                // One target must never end the round for the rest.
                Blast.log("SITE OUTAGES: could not judge", target.key(), "-", failed.getMessage());
            }
        }
        tell(turned, now);
    }

    /** What a turn of a target tells. */
    private enum Telling { DOWN, STILL, AGAIN }

    /**
     * One target's turn, told once the whole round is judged.
     *
     * @param outage the open row as the round read it
     * @param since  when it stopped answering
     * @param until  when it was first seen answering again, null while it fails
     */
    private record Turn(@NonNull Telling telling, @NonNull CheckTarget target, @NonNull Row outage,
                        CheckRule.@NonNull Verdict verdict, @NonNull Instant since, @Nullable Instant until) {

        /** @return what is told together: the names of one site that turned alike, else the target alone */
        @NonNull List<@Nullable Object> together() {
            if (!this.ofAddress()) {
                return Arrays.asList(this.telling, this.target.key());
            }
            return this.telling == Telling.DOWN
                ? Arrays.asList(this.telling, this.target.siteId(), this.verdict.family(), this.verdict.reason())
                : Arrays.asList(this.telling, this.target.siteId());
        }

        /** @return whether the target is one hostname of a site */
        boolean ofAddress() {
            return this.target.clusterAddress() && this.target.siteId() != null;
        }
    }

    /**
     * What one round turned.
     *
     * @param turns     what is due to be told
     * @param failing   every target seen answering before that fails in this round, told or not
     * @param beginning the sites with a told name whose first answer came in this round
     */
    private record Turned(@NonNull List<Turn> turns, @NonNull List<Turn> failing,
                             @NonNull Set<Integer> beginning) {
    }

    /** One target's move by its verdict and the open row it was read with (null: never seen answering). */
    private static void outsideStep(@NonNull CheckTarget target, @Nullable Row outage,
                                    CheckRule.@NonNull Verdict verdict, @NonNull Instant now,
                                    @NonNull Turned turned) {
        Instant upSeen = outage == null ? null : outage.get(SiteOutageModel.UP_SEEN_AT);
        Instant downSince = outage == null ? null : outage.get(SiteOutageModel.DOWN_SINCE);
        Instant alerted = outage == null ? null : outage.get(SiteOutageModel.DOWN_ALERTED_AT);
        switch (verdict.state()) {
            case UNASKED, UNDECIDED -> {
            }
            case ANSWERS -> {
                if (outage == null) {
                    opened(target.key(), target.siteId(), target.thingId(),
                        target.siteId() == null ? null : target.shownAddress(), now, null);
                } else if (alerted != null) {
                    outsideAnswered(target, outage, verdict, upSeen, downSince, now, turned);
                } else if (downSince != null) {
                    // Guarded by the start it read: a second sweeper's older answer never clears a newer outage.
                    unalerted(outage).and(SiteOutageModel.DOWN_SINCE.asRead(outage))
                        .assign(SiteOutageModel.DOWN_SINCE, null).assign(SiteOutageModel.FAMILY, null)
                        .assign(SiteOutageModel.REASON, null).assign(SiteOutageModel.DETAIL, null).updateAll();
                }
            }
            case FAMILY_FAILS, NOTHING_ANSWERS -> {
                if (outage == null || upSeen == null) {
                    return;
                }
                String family = verdict.family() == null ? null : verdict.family().token();
                turned.failing().add(new Turn(Telling.DOWN, target, outage, verdict,
                    downSince == null ? now : downSince, null));
                if (downSince == null) {
                    // The reason is kept from the first failing round, so a list says what is wrong before it is told.
                    unalerted(outage).and(SiteOutageModel.DOWN_SINCE.isNull()).assign(SiteOutageModel.DOWN_SINCE, now)
                        .assign(SiteOutageModel.FAMILY, family)
                        .assign(SiteOutageModel.REASON, verdict.reason() == null ? null : verdict.reason().token())
                        .assign(SiteOutageModel.DETAIL, verdict.detail()).updateAll();
                } else if (alerted != null) {
                    stillDown(target, outage, verdict, upSeen, downSince, now, turned);
                } else if (Duration.between(downSince, now).compareTo(Alerts.DOWN_AFTER) >= 0) {
                    if (latched(asRead(outage), verdict, now)) {
                        turned.turns().add(new Turn(Telling.DOWN, target, outage, verdict, downSince, null));
                    }
                } else if (!Objects.equals(family, outage.get(SiteOutageModel.FAMILY))) {
                    unalerted(outage).assign(SiteOutageModel.FAMILY, family).updateAll();
                }
            }
        }
    }

    /** Latches an outage as told, with what the alert says of it; @return whether this sweeper took the latch */
    private static boolean latched(@NonNull QueryBuilder<Row> guarded, CheckRule.@NonNull Verdict verdict,
                                   @NonNull Instant now) {
        return guarded.assign(SiteOutageModel.DOWN_ALERTED_AT, now)
            .assign(SiteOutageModel.FAMILY, verdict.family() == null ? null : verdict.family().token())
            .assign(SiteOutageModel.REASON, verdict.reason() == null ? null : verdict.reason().token())
            .assign(SiteOutageModel.DETAIL, verdict.detail())
            .assign(SiteOutageModel.ASKED_BY, String.join(", ", verdict.askers())).updateAll() > 0;
    }

    /**
     * A failing round inside a told outage: it breaks a run of answers, a rise from one family to nothing answering
     * is told once more, and a day in the one reminder goes out; one guarded statement for all of it.
     */
    private static void stillDown(@NonNull CheckTarget target, @NonNull Row outage, CheckRule.@NonNull Verdict verdict,
                                  @NonNull Instant upSeen, @NonNull Instant downSince, @NonNull Instant now,
                                  @NonNull Turned turned) {
        boolean breaks = upSeen.isAfter(downSince);
        boolean rises = outage.get(SiteOutageModel.FAMILY) != null && verdict.state() == CheckRule.State.NOTHING_ANSWERS;
        boolean reminds = outage.get(SiteOutageModel.REMINDED_AT) == null
            && Duration.between(downSince, now).compareTo(REMIND_AFTER) >= 0;
        if (!breaks && !rises && !reminds) {
            return;
        }
        QueryBuilder<Row> update = asRead(outage).and(SiteOutageModel.FAMILY.asRead(outage))
            .and(SiteOutageModel.REMINDED_AT.asRead(outage));
        if (breaks) {
            update = update.assign(SiteOutageModel.UP_SEEN_AT, downSince);
        }
        if (rises) {
            update = update.assign(SiteOutageModel.FAMILY, null)
                .assign(SiteOutageModel.REASON, verdict.reason() == null ? null : verdict.reason().token())
                .assign(SiteOutageModel.DETAIL, verdict.detail());
        }
        if (reminds) {
            update = update.assign(SiteOutageModel.REMINDED_AT, now);
        }
        if (update.updateAll() == 0) {
            return;
        }
        if (rises) {
            turned.turns().add(new Turn(Telling.DOWN, target, outage, verdict, downSince, null));
        }
        if (reminds) {
            turned.turns().add(new Turn(Telling.STILL, target, outage, verdict, downSince, null));
        }
    }

    /** An answering round inside a told outage: the first starts a run, the second in a row ends the outage. */
    private static void outsideAnswered(@NonNull CheckTarget target, @NonNull Row outage,
                                        CheckRule.@NonNull Verdict verdict, @Nullable Instant upSeen,
                                        @Nullable Instant downSince, @NonNull Instant now,
                                        @NonNull Turned turned) {
        if (downSince == null || upSeen == null || !upSeen.isAfter(downSince)) {
            asRead(outage).assign(SiteOutageModel.UP_SEEN_AT, now).updateAll();
            if (target.clusterAddress() && target.siteId() != null) {
                turned.beginning().add(target.siteId());
            }
            return;
        }
        turned.turns().add(new Turn(Telling.AGAIN, target, outage, verdict, downSince, upSeen));
    }

    /** Tells what the round turned, the names of one address that turned alike in one alert. */
    private static void tell(@NonNull Turned turned, @NonNull Instant now) {
        Map<List<@Nullable Object>, List<Turn>> together = new LinkedHashMap<>();
        for (Turn turn : turned.turns()) {
            try {
                // An outage ends here, or a little later when another told name of its address answers only now; a
                // sibling that comes and goes never holds it open past the bound.
                if (turn.telling() == Telling.AGAIN && (turn.ofAddress()
                        && turned.beginning().contains(turn.target().siteId())
                        && Duration.between(Objects.requireNonNull(turn.until()), now).compareTo(Alerts.DOWN_AFTER) < 0
                        || !closed(turn.outage(), Objects.requireNonNull(turn.until()), now))) {
                    continue;
                }
                together.computeIfAbsent(turn.together(), any -> new ArrayList<>()).add(turn);
            } catch (RuntimeException failed) {
                Blast.log("SITE OUTAGES: could not close", turn.target().key(), "-", failed.getMessage());
            }
        }
        for (List<Turn> turns : together.values()) {
            try {
                tellTogether(turns, turned.failing(), now);
            } catch (RuntimeException failed) {
                Blast.log("SITE OUTAGES: could not tell", turns.getFirst().target().key(), "-", failed.getMessage());
            }
        }
    }

    /** Sends the one alert of targets that turned alike, naming the names of the address it covers besides. */
    private static void tellTogether(@NonNull List<Turn> turns, @NonNull List<Turn> failing, @NonNull Instant now) {
        Turn first = turns.getFirst();
        CheckTarget target = first.target();
        Instant since = first.since();
        Instant until = first.until();
        for (Turn turn : turns) {
            since = turn.since().isBefore(since) ? turn.since() : since;
            until = until != null && turn.until() != null && turn.until().isAfter(until) ? turn.until() : until;
        }
        List<Turn> named = new ArrayList<>(turns);
        named.addAll(alsoCovered(turns, failing, now));
        Set<String> askers = new LinkedHashSet<>();
        Set<String> details = new LinkedHashSet<>();
        List<Microcopy> addresses = new ArrayList<>();
        boolean itself = target.siteId() != null;
        for (Turn turn : named) {
            askers.addAll(turn.verdict().askers());
            itself &= turn.verdict().itself();
            addresses.add(Microcopy.literal(turn.target().shownAddress()));
            if (turn.verdict().detail() != null) {
                details.add(turn.verdict().detail());
            }
        }
        CheckKind kind = kindOf(target);
        CheckFamily family = first.verdict().family();
        List<String> asked = List.copyOf(askers);
        Microcopy subject = switch (first.telling()) {
            case DOWN -> kind.down(target, family);
            case STILL -> kind.still(target);
            case AGAIN -> kind.again(target);
        };
        Microcopy text = switch (first.telling()) {
            case DOWN -> body(asked, target.shownAddress(), since, first.verdict().reason(),
                details.isEmpty() ? null : String.join(", ", details), family, itself, target.owner(), target.name());
            case STILL -> HohenheimMicrocopy.OUTSIDE_CHECK.of("still_body").withArg("count", asked.size())
                .withArg("askers", askersOf(asked)).withArg("address", target.shownAddress()).withArg("since", since);
            case AGAIN -> HohenheimMicrocopy.OUTSIDE_CHECK.of(addresses.size() > 1 ? "again_body_names" : "again_body")
                .withArg("duration", Duration.between(since, Objects.requireNonNull(until)));
        };
        if (addresses.size() > 1) {
            // The same words said of several names: a subject counts them past two, the text names every one.
            subject = addresses.size() == 2 ? subject.withArg("address", addresses)
                : subject.withArg("address", HohenheimMicrocopy.OUTSIDE_CHECK.of("address_more")
                    .withArg("address", target.shownAddress()).withArg("count", addresses.size() - 1));
            text = text.withArg("address", addresses);
        }
        // About its first name, so two alerts of one address in one round never fold into one inbox item.
        Alerts.trySend(first.telling() == Telling.AGAIN ? NotificationEvents.SITE_RECOVERED
            : NotificationEvents.SITE_DOWN, aboutOutside(target), subject, text);
    }

    /**
     * The names of the address an alert covers beside those due, each latched as told of it: for a down alert the
     * ones that fail alike in this round and are not told yet, for the reminder the ones told before it that still
     * fail.
     */
    private static @NonNull List<Turn> alsoCovered(@NonNull List<Turn> turns, @NonNull List<Turn> failing,
                                                   @NonNull Instant now) {
        Turn first = turns.getFirst();
        if (first.telling() == Telling.AGAIN || !first.ofAddress()) {
            return List.of();
        }
        Set<String> due = new HashSet<>();
        turns.forEach(turn -> due.add(turn.target().key()));
        List<Turn> covered = new ArrayList<>();
        for (Turn other : failing) {
            if (due.contains(other.target().key()) || !other.ofAddress()
                    || !Objects.equals(other.target().siteId(), first.target().siteId())) {
                continue;
            }
            try {
                if (first.telling() == Telling.DOWN ? coveredDown(first, other, now) : coveredStill(first, other, now)) {
                    covered.add(other);
                }
            } catch (RuntimeException unknown) {
                // Whether it was latched is not known: named, it may be told twice; left out, it may be told never.
                Blast.log("SITE OUTAGES: could not latch", other.target().key(), "-", unknown.getMessage());
                covered.add(other);
            }
        }
        return covered;
    }

    /** @return whether a down alert covers this failing name: it fails alike, is not told yet, and was latched now */
    private static boolean coveredDown(@NonNull Turn first, @NonNull Turn other, @NonNull Instant now) {
        // Not guarded by the start it read: its first failing round wrote that a moment ago, in this same round.
        return other.outage().get(SiteOutageModel.DOWN_ALERTED_AT) == null && other.together().equals(first.together())
            && latched(unalerted(other.outage()).and(SiteOutageModel.DOWN_SINCE.isNotNull()), other.verdict(), now);
    }

    /** @return whether a reminder covers this failing name: it was told of the same outage and is not reminded yet */
    private static boolean coveredStill(@NonNull Turn first, @NonNull Turn other, @NonNull Instant now) {
        Row outage = other.outage();
        Instant told = first.outage().get(SiteOutageModel.DOWN_ALERTED_AT);
        return outage.get(SiteOutageModel.DOWN_ALERTED_AT) != null && told != null && !other.since().isAfter(told)
            && outage.get(SiteOutageModel.REMINDED_AT) == null
            && asRead(outage).and(SiteOutageModel.REMINDED_AT.isNull()).assign(SiteOutageModel.REMINDED_AT, now)
                .updateAll() > 0;
    }

    /**
     * The words an outside outage of an own address was told in, read back from its open row: the app's page says
     * them once, as the alert did (board FO147 screen 2).
     *
     * @param server the server that serves the address
     * @param name   what it serves, by name
     * @param itself whether that server itself is answered by it now
     * @return null for a row no outage was told of
     */
    public static @Nullable Microcopy toldWords(@NonNull Row outage, @NonNull String server, @NonNull String name,
                                                boolean itself) {
        String address = outage.get(SiteOutageModel.ADDRESS);
        return address == null ? null : toldWords(outage, address, server, name, itself);
    }

    /**
     * {@link #toldWords(Row, String, String, boolean)} of a row that keeps no address of its own (a watched thing's),
     * told by {@code address}: what an assistant's read says of its open outage.
     */
    public static @Nullable Microcopy toldWords(@NonNull Row outage, @NonNull String address, @NonNull String server,
                                                @NonNull String name, boolean itself) {
        Instant since = outage.get(SiteOutageModel.DOWN_SINCE);
        if (since == null || outage.get(SiteOutageModel.DOWN_ALERTED_AT) == null) {
            return null;
        }
        String askedBy = outage.get(SiteOutageModel.ASKED_BY);
        List<String> askers = askedBy == null || askedBy.isBlank() ? List.of() : List.of(askedBy.split(", "));
        return body(askers, address, since, CheckFailure.forToken(outage.get(SiteOutageModel.REASON)),
            outage.get(SiteOutageModel.DETAIL), CheckFamily.forToken(outage.get(SiteOutageModel.FAMILY)), itself,
            server, name);
    }

    /** @return who asked, since when, why, and, for an own address, that its own server answers it */
    private static @NonNull Microcopy body(@NonNull List<String> askers, @NonNull String address,
                                           @NonNull Instant since, @Nullable CheckFailure failure,
                                           @Nullable String detail, @Nullable CheckFamily family, boolean itself,
                                           @NonNull String server, @NonNull String name) {
        Microcopy reason = failure == null ? HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_unknown")
            : failure.reason(detail, server);
        if (family == null) {
            return HohenheimMicrocopy.OUTSIDE_CHECK.of(itself ? "down_body_itself" : "down_body")
                .withArg("count", askers.size()).withArg("askers", askersOf(askers))
                .withArg("address", address).withArg("since", since).withArg("reason", reason)
                .withArg("server", server).withArg("name", name);
        }
        CheckFamily other = family == CheckFamily.IPV4 ? CheckFamily.IPV6 : CheckFamily.IPV4;
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("down_body_family").withArg("count", askers.size())
            .withArg("askers", askersOf(askers)).withArg("address", address)
            .withArg("family", family.label()).withArg("other", other.label()).withArg("since", since)
            .withArg("reason", reason);
    }

    /** @return the asking servers by name: "Kuifje", "Robbedoes and Kuifje", "Robbedoes, Kuifje and Gobelijn" */
    public static @NonNull Microcopy askersOf(@NonNull List<String> askers) {
        if (askers.size() < 2) {
            return HohenheimMicrocopy.OUTSIDE_CHECK.of("askers_one").withArg("first",
                askers.isEmpty() ? "" : askers.getFirst());
        }
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("askers_list")
            .withArg("first", String.join(", ", askers.subList(0, askers.size() - 1)))
            .withArg("last", askers.getLast());
    }

    private static @NonNull CheckKind kindOf(@NonNull CheckTarget target) {
        CheckKind kind = CheckKinds.get(target.kind());
        return kind == null ? CheckKinds.WEB : kind;
    }

    /** @return what an outside alert is about: the address or thing, never the site's inside reading */
    private static @NonNull String aboutOutside(@NonNull CheckTarget target) {
        return Alerts.about(SiteOutageModel.MODEL_ID, target.key());
    }

    /**
     * Notes that a report-in thing reported in: its open row's last report, made at its first report (the first
     * report is also the first answer).
     */
    public static void reported(@NonNull UUID thing) {
        String key = CheckTarget.thingKey(thing);
        Instant now = Now.instant();
        int stamped = Models.get(SiteOutageModel.class).find().where(SiteOutageModel.OPEN_KEY.eq(key))
            .assign(SiteOutageModel.REPORTED_AT, now).updateAll();
        if (stamped == 0) {
            SiteOutageModel outages = Models.get(SiteOutageModel.class);
            Row outage = outages.createEmptyRow();
            outage.set(SiteOutageModel.OPEN_KEY, key);
            outage.set(SiteOutageModel.WATCHED_THING_ID, thing);
            outage.set(SiteOutageModel.UP_SEEN_AT, now);
            outage.set(SiteOutageModel.REPORTED_AT, now);
            outages.insertAllIfAbsent(List.of(outage), SiteOutageModel.OPEN_KEY);
        }
    }

    /** Forgets every row of a watched thing that is deleted: its open row and its history. */
    public static void forgetThing(@NonNull UUID thing) {
        Models.get(SiteOutageModel.class).find().where(SiteOutageModel.WATCHED_THING_ID.eq(thing)).delete();
    }
}
