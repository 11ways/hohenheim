package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A person's lift reaches the servers sharing the spam service. The spam service is told at once that what this server
 * and its apps reported of the address up to then no longer counts, and the hourly sweep both says again what was not
 * confirmed and ends this server's own reputation bans whose reports another server took back.
 *
 * AIDEV-NOTE: a banned visitor is never looked up, so a reputation ban made here could not notice by itself that its
 * reports are gone: that is why the sweep asks. Other servers' own evidence stays, so a ban ends only when what is left
 * no longer reaches the threshold. A question left unanswered changes nothing and is asked again an hour later. What
 * was told and how far the list was read is kept in memory only: after a restart both start over, which the spam
 * service takes without a second effect.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedLifts {

    public static final SharedLifts INSTANCE = new SharedLifts();

    /** How long a lift is said again until the spam service confirms it: as long as it counts reports by default. */
    private static final Duration SAID_FOR = Duration.ofDays(7);

    /** The most lifts one sweep tells, and the most bans it asks anew about. */
    static final int MOST_PER_SWEEP = 100;

    /** After so many unanswered questions a sweep asks no more: one address failing never holds up the others. */
    private static final int MOST_UNANSWERED = 3;

    /** How far back every question reaches into the one before it: two servers' clocks differ. */
    private static final Duration OVERLAP = Duration.ofHours(1);

    private final JobRunner lane = JobRunner.createDaemonSerial("shared-lifts", JobRunner.CallerContext.DETACHED);

    /** The lifted bans the spam service confirmed, by id. */
    private final Set<Integer> told = ConcurrentHashMap.newKeySet();

    /** The connection {@link #told} and {@link #askFrom} are about: another one was told and asked nothing yet. */
    private @Nullable SpamserviceClient about;

    /** From which moment on, by the spam service's clock, the next question asks what was taken back. */
    private volatile long askFrom;

    private SharedLifts() {
    }

    /** Tells the spam service of a lift just made, in the background. */
    void lifted(int banId, @NonNull String address, @NonNull Instant at) {
        this.lane.fireAndForget(() -> {
            SpamserviceClient client = SpamserviceConnection.get().client();
            if (client != null) {
                tell(client, banId, address, at);
            }
        });
    }

    /** Says again what was not confirmed, then ends the reputation bans whose reports were taken back elsewhere. */
    public void sweep() {
        SpamserviceClient client = SpamserviceConnection.get().client();
        if (client == null) {
            return;
        }
        settleOn(client);
        tellMissed(client);
        endTakenBack(client);
    }

    /** Forgets what was told and asked over an earlier connection, which may have been to another spam service. */
    private synchronized void settleOn(@NonNull SpamserviceClient client) {
        if (this.about != client) {
            this.about = client;
            this.told.clear();
            this.askFrom = 0;
        }
    }

    /**
     * Tells of a lift, unless nothing may be said of its address ({@link SharedReports#keepsHome}).
     *
     * @return whether a next lift may be told: false once the service did not answer, or knows no withdrawals
     */
    private boolean tell(@NonNull SpamserviceClient client, int banId, @NonNull String address, @NonNull Instant at) {
        if (SharedReports.keepsHome(address)) {
            return true;
        }
        settleOn(client);
        try {
            client.withdrawReports(address, at.toEpochMilli());
        } catch (SpamserviceApiException unconfirmed) {
            return unconfirmed.status() == 400;
        }
        this.told.add(banId);
        return true;
    }

    private void tellMissed(@NonNull SpamserviceClient client) {
        List<Row> lifts = Models.get(BanModel.class).find()
            .where(BanModel.LIFTED_AT.gt(Now.instant().minus(SAID_FOR))).all();
        Set<Integer> recent = new HashSet<>();
        lifts.forEach(lift -> recent.add(lift.get(BanModel.ID)));
        this.told.retainAll(recent);
        List<Row> untold = lifts.stream().filter(lift -> !this.told.contains(lift.get(BanModel.ID))).toList();
        if (untold.isEmpty()) {
            return;
        }
        Map<String, List<Row>> bans = new HashMap<>();
        for (Row ban : Models.get(BanModel.class).find()
                .where(BanModel.IP.in(untold.stream().map(lift -> lift.get(BanModel.IP)).distinct().toList())).all()) {
            bans.computeIfAbsent(ban.get(BanModel.IP), ip -> new ArrayList<>()).add(ban);
        }
        int said = 0;
        for (Row lift : untold) {
            if (!stands(lift, bans.getOrDefault(lift.get(BanModel.IP), List.of()))) {
                continue;
            }
            if (said++ >= MOST_PER_SWEEP || !tell(client, lift.get(BanModel.ID),
                    BanService.addressOf(lift.get(BanModel.IP)), lift.get(BanModel.LIFTED_AT))) {
                return;
            }
        }
    }

    /**
     * @return whether a lift said the address is welcome and still does: it left no older ban of it in force, and no
     *         person banned it since. An automatic ban since is over newer evidence, which the lift says nothing of
     */
    private static boolean stands(@NonNull Row lift, @NonNull List<Row> bans) {
        return bans.stream().noneMatch(ban -> ban.get(BanModel.ID) > lift.get(BanModel.ID)
            ? BanModel.SOURCE_MANUAL.equals(ban.get(BanModel.SOURCE)) : BanModel.blockedNow(ban, Now.instant()));
    }

    private void endTakenBack(@NonNull SpamserviceClient client) {
        Map<String, Row> held = new HashMap<>();
        long oldest = Long.MAX_VALUE;
        for (Row ban : BanService.INSTANCE.reputationBans()) {
            held.put(ban.get(BanModel.IP), ban);
            oldest = Math.min(oldest, ban.get(BanModel.CREATED_AT).toEpochMilli());
        }
        if (held.isEmpty()) {
            return;
        }
        long asked = Now.millis();
        List<SpamserviceClient.Withdrawal> takenBack =
            client.withdrawals(Math.max(this.askFrom, oldest - OVERLAP.toMillis()));
        if (takenBack == null) {
            return;
        }
        // A full answer may have more after its last one; the next question starts there, or at the first unanswered.
        long next = takenBack.size() < SpamserviceClient.MAX_WITHDRAWALS ? asked - OVERLAP.toMillis()
            : takenBack.getLast().at();
        int judged = 0;
        int unanswered = 0;
        for (SpamserviceClient.Withdrawal withdrawal : takenBack) {
            Row ban = held.get(BanService.normalizeBanTarget(withdrawal.ip()));
            if (ban == null) {
                continue;
            }
            if (judged++ >= MOST_PER_SWEEP || unanswered >= MOST_UNANSWERED) {
                next = Math.min(next, withdrawal.at());
                break;
            }
            Boolean earned = ReputationBanPolicy.INSTANCE.stillEarnsBan(client, withdrawal.ip(), daysSince(ban));
            if (earned == null) {
                unanswered++;
                next = Math.min(next, withdrawal.at());
            } else if (!earned) {
                BanService.INSTANCE.endReputationBan(ban);
                held.remove(ban.get(BanModel.IP));
            }
        }
        this.askFrom = next;
    }

    /** @return how many days ago a ban was made, a begun one included: its reports are that much older */
    private static int daysSince(@NonNull Row ban) {
        return (int) Duration.between(ban.get(BanModel.CREATED_AT), Now.instant()).toDays() + 1;
    }
}
