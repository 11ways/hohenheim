package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Bans here, before they come, the addresses the other servers sharing the spam service banned over what only a program
 * does: every {@link #ASK_EVERY} it asks which verdicts were reported since the last answer and bans each from
 * everything, wherever the other server saw it ({@link BanScope#ofVerdict}).
 *
 * AIDEV-NOTE: how far was read is kept in memory only, so the first question after a start or over a new connection
 * goes back as far as the spam service counts reports, and a server that was away catches up. It moves on only past a
 * page that was dealt with whole: a page the hourly budget or a failure cut off is asked again, and what of it is
 * banned already costs nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedVerdicts {

    public static final SharedVerdicts INSTANCE = new SharedVerdicts(BanService.INSTANCE,
        () -> SpamserviceConnection.get().client());

    /** What {@link SpamserviceHealth} calls these questions. */
    static final String HEALTH_CAPABILITY = "other servers' bans";

    private static final Duration ASK_EVERY = Duration.ofSeconds(30);

    /** After a question the spam service does not know or allow, and once the hour's budget is spent. */
    static final Duration ASK_LATER = Duration.ofMinutes(10);

    /** After a question it did not answer. */
    private static final Backoff UNANSWERED = Backoff.exponential(ASK_EVERY, 2, ASK_LATER)
        .honouringUpTo(ASK_LATER);

    private final BanService bans;
    private final Supplier<@Nullable SpamserviceClient> connection;
    private boolean started;

    /** The connection {@link #since} is about: another one was asked nothing yet. */
    private @Nullable SpamserviceClient about;

    /** From which moment on, by the spam service's clock, the next question asks; 0 for as far as it counts. */
    private long since;
    private long notBefore;
    private int failures;

    SharedVerdicts(@NonNull BanService bans, @NonNull Supplier<@Nullable SpamserviceClient> connection) {
        this.bans = bans;
        this.connection = connection;
    }

    /** Starts asking, once. */
    synchronized void start() {
        if (!this.started) {
            this.started = true;
            JobRunner.createDaemonSerial("shared-verdicts", JobRunner.CallerContext.DETACHED).scheduleRepeating(
                () -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BAN_WRITER, this::ask),
                ASK_EVERY.toMillis());
        }
    }

    /** Asks what was reported since the last answer and bans it, unless a question may not be asked yet. */
    synchronized void ask() {
        SpamserviceClient client = this.connection.get();
        if (client == null || !HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return;
        }
        if (this.about != client) {
            this.about = client;
            this.since = 0;
            this.notBefore = 0;
            this.failures = 0;
        }
        ReputationScore.Settings settings = ReputationBanPolicy.INSTANCE.settings();
        if (Now.millis() < this.notBefore || settings.categories().isEmpty()) {
            return;
        }
        try {
            boolean more = true;
            while (more) {
                ReportedVerdicts page = client.verdicts(this.since);
                if (!this.banAll(page, settings)) {
                    this.wait(ASK_LATER);
                    return;
                }
                more = page.more() && page.until() > this.since;
                this.since = page.until();
            }
            this.failures = 0;
            SpamserviceHealth.active().recordSuccess(HEALTH_CAPABILITY);
        } catch (SpamserviceApiException refused) {
            // A spam service from before this question, or one that does not trust this server: no outage, and the other
            // servers' bans still come by the look-up of whoever visits.
            if (refused.status() == 404 || refused.status() == 405 || refused.status() == 403) {
                this.wait(ASK_LATER);
                return;
            }
            this.failed(refused.getMessage(), refused.retryAfter());
        } catch (RuntimeException failure) {
            Blast.log("BANS: the other servers' bans could not be taken over -", failure);
            this.failed(failure.getMessage(), null);
        }
    }

    private void failed(@Nullable String detail, @Nullable Duration named) {
        SpamserviceHealth.active().recordFailure(HEALTH_CAPABILITY, detail);
        this.wait(UNANSWERED.delayAfter(++this.failures, named));
    }

    private void wait(@NonNull Duration wait) {
        this.notBefore = Now.millis() + wait.toMillis();
    }

    /** @return whether the page was dealt with whole: false once the hour's budget is spent */
    private boolean banAll(@NonNull ReportedVerdicts page, ReputationScore.@NonNull Settings settings) {
        // The first question may come before the first sweep resolved the names on the never-ban list and of the linked
        // servers, whose addresses would be banned until then.
        ProtectedVisitors.resolveNames();
        List<String> addresses = page.verdicts().stream().map(ReportedVerdicts.Verdict::ip).toList();
        Set<String> held = this.bans.heldAmong(addresses);
        Duration counted = Duration.ofDays(page.windowDays());
        for (ReportedVerdicts.Verdict verdict : page.verdicts()) {
            // A verdict this build does not know bans nothing: what it was earned over is not known either.
            BanScope seenAt = BanScope.ofVerdict(verdict.type());
            String key = BanService.normalizeBanTarget(verdict.ip());
            if (seenAt == null || key == null || held.contains(key) || !counts(verdict.type(), settings)) {
                continue;
            }
            String evidence = verdict.evidence() == null ? verdict.type() : verdict.evidence();
            BanService.Reports reports = new BanService.Reports(counted, Instant.ofEpochMilli(verdict.at()));
            if (!this.bans.verdictBan(verdict.ip(), seenAt, reports,
                    HohenheimSecurity.verdictCause(verdict.type(), evidence))) {
                return false;
            }
        }
        return true;
    }

    /** @return whether a verdict bans here: one over sites only while its category feeds reputation bans */
    private static boolean counts(@NonNull String type, ReputationScore.@NonNull Settings settings) {
        return BanScope.SSH_ATTACKER_BANNED.equals(type)
            || settings.categories().contains(type.substring(0, type.indexOf('.')));
    }
}
