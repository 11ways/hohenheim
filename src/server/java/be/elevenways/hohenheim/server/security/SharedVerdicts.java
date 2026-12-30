package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Bans here, before they come, the addresses the other servers sharing the spam service banned over what only a program
 * does: every {@link #ASK_EVERY} it asks which verdicts were reported since the last answer and bans each from
 * everything, wherever the other server saw it ({@link BanScope#ofVerdict}). What the service added up over every
 * server's reports ({@link ReportedVerdicts.Kept}) comes with them.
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
        () -> SpamserviceConnection.get().client(), SshAuthWatcher.INSTANCE::knowsThePast);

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
    private final BooleanSupplier signInsKnown;
    private boolean started;

    /** The connection {@link #since} is about: another one was asked nothing yet. */
    private @Nullable SpamserviceClient about;

    /** From which moment on, by the spam service's clock, the next question asks; 0 for as far as it counts. */
    private long since;
    private long notBefore;
    private int failures;

    /** From where to ask again for what was added up and could not be judged, -1 for nowhere. */
    private long unjudgedFrom = -1;

    SharedVerdicts(@NonNull BanService bans, @NonNull Supplier<@Nullable SpamserviceClient> connection) {
        this(bans, connection, () -> true);
    }

    /** @param signInsKnown whether it is known who signed in at this server's SSH before it started watching */
    SharedVerdicts(@NonNull BanService bans, @NonNull Supplier<@Nullable SpamserviceClient> connection,
                   @NonNull BooleanSupplier signInsKnown) {
        this.bans = bans;
        this.connection = connection;
        this.signInsKnown = signInsKnown;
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
            this.unjudgedFrom = -1;
        }
        ReputationScore.Settings settings = ReputationBanPolicy.INSTANCE.settings();
        if (Now.millis() < this.notBefore || settings.categories().isEmpty()) {
            return;
        }
        try {
            boolean more = true;
            while (more) {
                boolean judges = this.signInsKnown.getAsBoolean();
                ReportedVerdicts page = client.verdicts(this.since);
                judges &= page.exitsKnown();
                if (judges && this.unjudgedFrom >= 0) {
                    this.since = Math.min(this.since, this.unjudgedFrom);
                    this.unjudgedFrom = -1;
                    continue;
                }
                if (!judges && this.unjudgedFrom < 0) {
                    this.unjudgedFrom = this.since;
                }
                if (!this.banAll(page, settings, judges)) {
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

    /**
     * @param judges whether what was added up may ban now
     * @return whether the page was dealt with whole: false while something of it is still to be made
     */
    private boolean banAll(@NonNull ReportedVerdicts page, ReputationScore.@NonNull Settings settings, boolean judges) {
        // The first question may come before the first sweep resolved the names on the never-ban list and of the linked
        // servers, whose addresses would be banned until then.
        ProtectedVisitors.resolveNames();
        // The service names an IPv6 visitor by the first address of its /64, so it is the whole /64 that is judged: one
        // that holds a server of ours is refused, and who attacks from there is banned where it does so.
        List<String> addresses = page.verdicts().stream().map(verdict -> IpLiterals.subnetKey(verdict.ip()))
            .filter(Objects::nonNull).toList();
        Set<String> held = this.bans.heldAmong(addresses);
        Duration counted = Duration.ofDays(page.windowDays());
        for (ReportedVerdicts.Verdict verdict : page.verdicts()) {
            if (verdict.kept() != null) {
                if (judges && !this.banKept(verdict, verdict.kept(), counted, settings, held)) {
                    return false;
                }
                continue;
            }
            // A verdict this build does not know bans nothing: what it was earned over is not known either.
            BanScope seenAt = BanScope.ofVerdict(verdict.type());
            String key = IpLiterals.subnetKey(verdict.ip());
            if (seenAt == null || key == null || held.contains(key) || !counts(verdict.type(), settings)) {
                continue;
            }
            String evidence = verdict.evidence() == null ? verdict.type() : verdict.evidence();
            BanService.Reports reports = new BanService.Reports(counted, Instant.ofEpochMilli(verdict.at()));
            if (!this.bans.verdictBan(key, seenAt, reports,
                    HohenheimSecurity.verdictCause(verdict.type(), evidence))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Bans over what an address did at every server together: over failed logins and sign-ins as the service added them up, over one
     * for a name nobody has, or with a password where none is accepted, for what is left of its pause, over probes only
     * from as many on as ban whoever visits.
     *
     * @return whether it was dealt with
     */
    private boolean banKept(ReportedVerdicts.@NonNull Verdict verdict, ReportedVerdicts.@NonNull Kept kept,
                            @NonNull Duration counted, ReputationScore.@NonNull Settings settings,
                            @NonNull Set<String> held) {
        String key = IpLiterals.subnetKey(verdict.ip());
        BanService.Reports reports = new BanService.Reports(counted, Instant.ofEpochMilli(verdict.at()));
        if (FailedLogins.NOBODYS.contains(verdict.type())) {
            return key == null || held.contains(key)
                || this.bans.pause(key, reports, HohenheimSecurity.oneLoginCause(verdict.type()));
        }
        boolean again = SiteProbes.KEPT_SECRET_FILES.equals(verdict.type());
        if (again || SiteProbes.SECRET_FILE.equals(verdict.type())) {
            return key == null || held.contains(key) || !counts(verdict.type(), settings)
                || this.bans.secretFilesBan(key, again, reports, again
                    ? HohenheimSecurity.keptCause(verdict.type(), kept) : HohenheimSecurity.secretFileCause());
        }
        BanScope seenAt = switch (verdict.type()) {
            case ReportedVerdicts.KEPT_FAILING -> BanScope.SSH;
            case ReportedVerdicts.KEPT_GUESSING -> counts(verdict.type(), settings) ? BanScope.WEB : null;
            case ReportedVerdicts.KEPT_PROBING -> kept.count() * ThreatScorer.PROBE_WEIGHT >= settings.threshold()
                && counts(verdict.type(), settings) ? BanScope.WEB : null;
            // Nothing this build knows, so nothing it can say a ban over.
            default -> null;
        };
        return seenAt == null || key == null || held.contains(key) || this.bans.keptBan(key, seenAt, reports,
            HohenheimSecurity.keptCause(verdict.type(), kept));
    }

    /** @return whether a verdict bans here: one over sites only while its category feeds reputation bans */
    private static boolean counts(@NonNull String type, ReputationScore.@NonNull Settings settings) {
        return BanScope.SSH_ATTACKER_BANNED.equals(type)
            || settings.categories().contains(type.substring(0, type.indexOf('.')));
    }
}
