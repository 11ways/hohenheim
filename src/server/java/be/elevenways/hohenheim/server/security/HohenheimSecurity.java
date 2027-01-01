package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.protoblast.common.i18n.MicrocopyFilter;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.KnownSecurityEvents;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.http.OwnAddresses;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSinks;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.sftp.server.SftpLoginEvents;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Boot wiring for the native security engine: the process-wide
 * {@link ThreatScorer} (fed by the proxy dispatcher and the in-process
 * {@link SecurityEvents} sink) and its auto-ban hookup into
 * {@link BanService}. Event ANALYTICS live in spamservice: Hohenheim's own
 * events travel there through the sink installed by {@code SpamserviceConnection};
 * nothing is stored locally.
 */
public final class HohenheimSecurity {

    private static final ThreatScorer SCORER = new ThreatScorer();

    /**
     * Where a change of the never-ban list or of the linked servers re-resolves their hostnames, off the writer's
     * thread: one lane, so refreshes run in order; a daemon one, since it only resolves names and a resolver that
     * never answers must not hold a stop.
     */
    private static final JobRunner PROTECTED_REFRESH = JobRunner.createDaemonSerial("protected-visitors-refresh");
    private static volatile boolean booted = false;

    static {
        SCORER.setAutoBanTrigger(HohenheimSecurity::onThresholdCrossed);
    }

    private HohenheimSecurity() {
    }

    /** The shared threat scorer feeding automatic bans. */
    public static @NonNull ThreatScorer scorer() {
        return SCORER;
    }

    /**
     * Idempotent boot: install the local event sink, describe the event-type
     * vocabulary, make sure the own-IP ban guard has addresses, and bring
     * nftables plus the ban cache in line with the database.
     *
     * AIDEV-NOTE: only the ENFORCEMENT half (BanService: ban cache, nftables,
     * auto-bans) is behind roles.firewall. The event sink, the vocabulary and
     * the local-address discovery are observability every install wants -- a
     * DNS appliance still reports its security events to spamservice.
     */
    public static synchronized void boot() {
        if (!booted) {
            booted = true;
            SecurityEventSinks.disclose(SharedReports.INSTANCE);
            SecurityEvents.addSink(HohenheimSecurity::acceptLocalEvent);
            HohenheimSettings.Security.NEVER_BAN.addChangeListener((context, next, previous) ->
                PROTECTED_REFRESH.offer(() -> protectionsChanged(NeverBanHostnames.INSTANCE::refresh)));
            HohenheimSettings.Security.NFTABLES_ENABLED.addChangeListener((context, next, previous) ->
                PROTECTED_REFRESH.offer(HohenheimSecurity::enforcementChanged));
            HohenheimSettings.Security.BANS_ENABLED.addChangeListener((context, next, previous) -> {
                if (HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED)) {
                    PROTECTED_REFRESH.offer(HohenheimSecurity::enforcementChanged);
                }
            });
            HohenheimSettings.Security.SPAMHAUS_DROP_ENABLED.addChangeListener((context, next, previous) ->
                PROTECTED_REFRESH.offer(() -> inTheKernel(ListedNetworks.INSTANCE::refresh)));
            CountryRules.SEAM.install(CountryGate.RULES);
            // SSH opens for whoever signed in from abroad now, not at the next round.
            KnownPeople.INSTANCE.onNewAddress(() -> inTheKernel(CountryGate.INSTANCE::admittedChanged));
            for (SettingDefinition<List<String>> countries : List.of(HohenheimSettings.Security.SSH_COUNTRIES,
                    HohenheimSettings.Security.REFUSED_COUNTRIES)) {
                countries.addChangeListener((context, next, previous) ->
                    PROTECTED_REFRESH.offer(() -> inTheKernel(CountryGate.INSTANCE::refresh)));
            }
            for (SettingDefinition<Boolean> trap : List.of(HohenheimSettings.SshTrap.ENABLED,
                    HohenheimSettings.SshTrap.KEEP_PASSWORDS)) {
                trap.addChangeListener((context, next, previous) -> SshTrap.INSTANCE.switched());
            }
            // Nobody names their own addresses twice: what is never banned is never counted by a request limit either.
            OwnAddresses.Named.SEAM.install(ProtectedVisitors::named);
            // The spam service knows this server's client by its id: a connect gives it the name it has by now.
            HohenheimSettings.Security.REPORTS_NAME_THIS_SERVER.addChangeListener((context, next, previous) ->
                SpamserviceConnection.get().reconnect());
            HohenheimSettings.Cluster.NAME.addChangeListener((context, next, previous) ->
                SpamserviceConnection.get().reconnect());
            LinkedServerModel.SCHEMA.addAfterSaveHook(context -> linkedServersChanged());
            LinkedServerModel.SCHEMA.addAfterRemoveHook(context -> linkedServersChanged());
            describeEventTypes();
        }
        // The own-public-IP ban guard reads these: populate them BEFORE enforcement starts, an empty list would leave
        // the server's own address bannable at the first request.
        UpdateSystemIpAddresses.ensureDiscovered();
        if (HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            KnownPeople.INSTANCE.boot();
            BanService.INSTANCE.boot();
            LoginTries.INSTANCE.boot();
            ListedNetworks.INSTANCE.boot();
            CountryGate.INSTANCE.boot();
            SharedVerdicts.INSTANCE.start();
            // The sshd tail is ENFORCEMENT-tier too: it exists to produce bans, and a
            // node that does not enforce them has no reason to read another daemon's log.
            if (HohenheimSettings.isOn(HohenheimSettings.Security.SSH_WATCH_ENABLED)) {
                SshAuthWatcher.INSTANCE.start();
                if (SshRecording.wanted()) {
                    SshRecorder.INSTANCE.start();   // what was written meanwhile, before the first minute asks how it stands
                }
            }
        } else {
            BanService.INSTANCE.leaveKernel();
            Blast.slog("hohenheim.role_disabled", java.util.Map.of(
                "role", HohenheimRoles.Role.FIREWALL.token(),
                "skipped", "ban enforcement (cache warmup, nftables, auto-bans)"));
        }
    }

    /** Resolves the linked servers again once the change is there to read, where one joined, left or moved. */
    private static void linkedServersChanged() {
        Models.get(LinkedServerModel.class).getResolvedDatasource().afterCommit(
            HohenheimSecurity::linkedServersMoved);
    }

    /** Resolves the linked servers again in the background where one is elsewhere now, a master's other server too. */
    public static void linkedServersMoved() {
        PROTECTED_REFRESH.offer(() -> protectionsChanged(LinkedServerHostnames.INSTANCE::refreshIfChanged));
    }

    /** Resolves what changed, then frees an address protected from now on that the kernel still drops. */
    private static void protectionsChanged(@NonNull Runnable resolve) {
        resolve.run();
        inTheKernel(BanService.INSTANCE::reconcileKernel);
        inTheKernel(ListedNetworks.INSTANCE::reconcile);
        inTheKernel(CountryGate.INSTANCE::admittedChanged);
    }

    private static void enforcementChanged() {
        inTheKernel(BanService.INSTANCE::enforcementChanged);
        inTheKernel(ListedNetworks.INSTANCE::enforce);
        inTheKernel(CountryGate.INSTANCE::enforce);
    }

    private static void inTheKernel(@NonNull Runnable change) {
        if (HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.NFT_RESYNC, change);
        }
    }

    /**
     * Waits for the hostname refreshes a change of the linked servers or the never-ban list asked for, for tests.
     *
     * @return false when one was still resolving after the timeout
     */
    public static boolean awaitHostnamesIdle(@NonNull Duration timeout) {
        return PROTECTED_REFRESH.awaitIdle(timeout);
    }

    /**
     * The ban's reason is what tipped it, in words, resolved in the installation's content locale like every stored
     * reason ("Tried 26 names this server does not serve"), never the score that only the scorer can read.
     */
    private static void onThresholdCrossed(ThreatScorer.@NonNull Crossing crossing) {
        if (!HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            return;   // scoring stays observability; the BAN is enforcement
        }
        String seen = HohenheimViolations.textOf(causeOf(crossing.type(), crossing.events()));
        String reason = crossing.fast()
            ? HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of("fast").withArg("cause", seen)) : seen;
        if (crossing.suspect() == BanLadder.Suspect.PROGRAM && AnsweredVisitors.INSTANCE.onlyAttacked(crossing.ip(),
                Duration.ofSeconds(SCORER.windowSeconds()))) {
            BanService.INSTANCE.attackerBan(crossing.ip(), crossing.type(), reason);
        } else {
            BanService.INSTANCE.autoBan(crossing.ip(), crossing.type(), crossing.suspect(), reason);
        }
    }

    /**
     * THE label of every security event type this application shows an operator, keyed by
     * the stored dotted type.
     *
     * AIDEV-NOTE: a MAP rather than a run of describe() calls, because it is the only
     * thing that can be drift-tested: {@code SecurityEventTypeLabelsTest} asserts it
     * covers {@link SecurityEventTypes#builtIns()} and that every key it names resolves
     * in en AND nl. A type described nowhere renders as its raw dotted token in the ban
     * list, which is the state the F6(c) finding reported for {@code proxy.domain_miss}.
     */
    static final Map<String, Microcopy> EVENT_LABELS;

    /**
     * What tipped an automatic ban for each type, by the same copy key as its label: a sentence counting the
     * events ("Asked {$count} times for names this server does not serve"). Drift-tested beside the labels.
     */
    static final Map<String, Microcopy> EVENT_CAUSES;

    static {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put(SecurityEventTypes.DOMAIN_MISS, "domain_miss");
        keys.put(SecurityEventTypes.PROBE, "probe");
        keys.put(SiteProbes.SECRET_FILE, "secret_file");
        keys.put(SiteProbes.ATTACK, "site_attack");
        keys.put(SiteProbes.SUSPECT, "site_suspect");
        keys.put(SecurityEventTypes.SITE_LOGIN_FAILED, "site_login_failed");
        keys.put(SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT, "site_login_unknown_account");
        keys.put(SecurityEventTypes.SITE_LOGIN_ATTEMPT, "site_login_attempt");
        keys.put(SecurityEventTypes.ATTACKER_BANNED, "attacker_banned");
        keys.put(BanScope.SSH_ATTACKER_BANNED, "ssh_attacker_banned");
        keys.put(BanScope.SSH_SERVER_LOGIN_FAILED, "ssh_server_login_failed");
        keys.put(BanScope.SSH_UNKNOWN_NAME, "ssh_unknown_name");
        keys.put(BanScope.SSH_PASSWORD_TRIED, "ssh_password_tried");
        keys.put(SecurityEventTypes.AUTH_LOGIN_FAILED, "login_failed");
        keys.put(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED, "login_succeeded");
        keys.put(SecurityEventTypes.AUTH_LOCKOUT, "lockout");
        keys.put(SecurityEventTypes.RATE_LIMITED, "rate_limited");
        keys.put(SecurityEventTypes.CSRF_FAILURE, "csrf_failure");
        keys.put(SecurityEventTypes.PERMISSION_DENIED, "permission_denied");
        keys.put(SecurityEventTypes.WS_ORIGIN_REFUSED, "ws_origin_refused");
        keys.put(SecurityEventTypes.WS_AUTH_REFUSED, "ws_auth_refused");
        keys.put(SecurityEventTypes.SSH_INVALID_USER, "ssh_invalid_user");
        keys.put(SecurityEventTypes.SSH_PASSWORD_FAILED, "ssh_password_failed");
        keys.put(SecurityEventTypes.SSH_PUBLICKEY_FAILED, "ssh_publickey_failed");
        keys.put(SecurityEventTypes.SSH_PREAUTH_ABORT, "ssh_preauth_abort");
        keys.put(SecurityEventTypes.SSH_MAX_ATTEMPTS, "ssh_max_attempts");
        keys.put(SecurityEventTypes.SSH_PROTOCOL_ABUSE, "ssh_protocol_abuse");
        Map<String, Microcopy> labels = new LinkedHashMap<>();
        Map<String, Microcopy> causes = new LinkedHashMap<>();
        keys.forEach((type, key) -> {
            labels.put(type, HohenheimMicrocopy.SECURITY_EVENT_TYPE.of(key));
            causes.put(type, HohenheimMicrocopy.BAN_CAUSE.of(key));
        });
        EVENT_LABELS = Map.copyOf(labels);
        EVENT_CAUSES = Map.copyOf(causes);
    }

    /**
     * What tipped an automatic ban, in words: how many events of this type the actor set off inside the scoring
     * window. A type this application describes nowhere names its own dotted spelling.
     */
    static @NonNull Microcopy causeOf(@Nullable String type, int events) {
        Microcopy cause = type == null ? null : EVENT_CAUSES.get(type);
        if (cause != null) {
            return cause.withArg("count", events);
        }
        return HohenheimMicrocopy.BAN_CAUSE.of("other_event").withArg("count", events)
            .withArg("event", labelOf(type));
    }

    /** The event categories a reputation may ban over, in words, by the category itself. */
    static final Map<String, Microcopy> CATEGORY_LABELS = Map.of(
        "spam", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_spam"),
        "auth", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_auth"),
        "proxy", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_proxy"),
        "ssh", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_ssh"),
        "ws", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_ws"),
        "http", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_http"),
        "site", HohenheimMicrocopy.SECURITY_EVENT_TYPE.of("category_site"));

    /**
     * What tipped a ban over a shared reputation, in words: how many events were reported and of which categories, of
     * those that still weigh something. The weighing itself is on the reputation page.
     *
     * @param words what makes text of a copy, in one language
     */
    static @NonNull String reputationCause(@NonNull ReputationScore score, @NonNull Function<Microcopy, String> words) {
        long events = 0;
        List<String> kinds = new ArrayList<>();
        for (ReputationScore.CategoryScore category : score.categories()) {
            if (category.net() > 0) {
                events += category.events();
                Microcopy label = CATEGORY_LABELS.get(category.category());
                kinds.add(label == null ? category.category() : words.apply(label));
            }
        }
        return words.apply(HohenheimMicrocopy.BAN_CAUSE.of("reputation").withArg("count", events)
            .withArg("kinds", String.join(", ", kinds)));
    }

    /**
     * The reason of a ban another of our servers made first, in words: from what, and over what it did there.
     *
     * @param verdict  the event type of its verdict
     * @param evidence the event type that earned it there
     */
    static @NonNull String verdictCause(@NonNull String verdict, @NonNull String evidence) {
        Microcopy cause = HohenheimMicrocopy.BAN_CAUSE.of(BanScope.SSH_ATTACKER_BANNED.equals(verdict)
            ? "other_server_ssh" : "other_server");
        return HohenheimViolations.textOf(cause.withArg("reason", HohenheimViolations.textOf(labelOf(evidence))));
    }

    /**
     * The reason of a ban over what an address kept doing at all our servers together, in words.
     *
     * @param type what the spam service told of it, the probes for one this build has no words for
     */
    static @NonNull String keptCause(@NonNull String type, ReportedVerdicts.@NonNull Kept kept) {
        return HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of(
                switch (type) {
                    case ReportedVerdicts.KEPT_FAILING -> "kept_failing";
                    case ReportedVerdicts.KEPT_GUESSING -> "kept_guessing";
                    default -> "kept_probing";
                })
            .withArg("count", kept.count()).withArg("days", kept.days()).withArg("servers", kept.servers()));
    }

    /**
     * The reason SSH closes for an hour over one login another of our servers saw, in words.
     *
     * @param type one of {@link FailedLogins#NOBODYS}
     */
    static @NonNull String oneLoginCause(@NonNull String type) {
        return HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of(FailedLogins.PASSWORD_TRIED.equals(type)
            ? "other_server_password_tried" : "other_server_unknown_name"));
    }

    /** The reason the sites close for an hour over a secret file another of our servers was asked for, in words. */
    static @NonNull String secretFileCause() {
        return HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of("other_server_secret_file"));
    }

    /** @return the event type in words: this application's label, else a description registered for it, else itself */
    private static @NonNull Microcopy labelOf(@Nullable String type) {
        Microcopy own = type == null ? null : EVENT_LABELS.get(type);
        Microcopy described = own != null || type == null ? own : KnownSecurityEvents.descriptionOf(type);
        return described != null ? described : Microcopy.literal(String.valueOf(type));
    }

    /**
     * The reason automatic bans stored before the reason named its cause, which only the scorer could read.
     *
     * AIDEV-NOTE: such rows still exist (an auto ban's history outlives its expiry; Starfleet once held 305);
     * {@link #legacyCause} reads them in the current style from their stored event type. Nothing writes this shape
     * any more and nothing rewrites the stored rows.
     */
    private static final Pattern LEGACY_REASON = Pattern.compile("score \\d+ over threshold");

    /** The filter of a cause told without a count: the old score line recorded how many events no longer. */
    private static final String UNCOUNTED = "uncounted";

    /**
     * A stored automatic-ban reason in the current style when it is the legacy score line: its event type's cause
     * without a count ("Tried names this server does not serve"), since the score is not how many events there were.
     *
     * @return the cause in words, null when the reason is not the legacy score line
     */
    public static @Nullable Microcopy legacyCause(@Nullable String reason, @Nullable String type) {
        if (reason == null || !LEGACY_REASON.matcher(reason).matches()) {
            return null;
        }
        Microcopy cause = type == null ? null : EVENT_CAUSES.get(type);
        return cause != null ? cause.withFilter(MicrocopyFilter.TARGET.filterName(), UNCOUNTED)
            : HohenheimMicrocopy.BAN_CAUSE.of("other_event", UNCOUNTED)
                .withArg("event", labelOf(type));
    }

    /** Describe the event types the admin surfaces display (labels resolve via microcopy). */
    private static void describeEventTypes() {
        KnownSecurityEvents.register(SecurityEventTypes.DOMAIN_MISS);
        for (Map.Entry<String, Microcopy> label : EVENT_LABELS.entrySet()) {
            KnownSecurityEvents.describe(label.getKey(), label.getValue());
        }
    }

    /**
     * The in-process sink: events this JVM reports through the core funnel
     * feed the local scorer for immediate banning (storage/analytics is
     * spamservice's job via the core remote sink). NON-domain-miss types
     * only -- the dispatcher already scores domain misses directly, and
     * double-feeding would double their weight.
     */
    private static void acceptLocalEvent(@NonNull SecurityEvent event) {
        acceptLocalEvent(event, SCORER);
    }

    /**
     * Testable local-scoring gate: a positive signal never scores, a sign-in a site accepted forgives there and makes
     * its address a known one.
     */
    static void acceptLocalEvent(@NonNull SecurityEvent event, @NonNull ThreatScorer scorer) {
        String site = event.detail() == null ? null : event.detail().get(ThreatScorer.SITE_DETAIL);
        if (SecurityEventTypes.AUTH_LOGIN_SUCCEEDED.equals(event.type()) && site != null) {
            scorer.recordSignIn(event.remoteIp(), site);
            KnownPeople.INSTANCE.signedInAtSite(event.remoteIp());
        }
        if (SftpLoginEvents.isSignIn(event)) {
            KnownPeople.INSTANCE.signedInOverSftp(event.remoteIp());
        }
        // One refused key of an SFTP login says nothing yet: a client offers all it holds.
        if (SftpLoginEvents.namesNobody(event) || SftpLoginEvents.isConnection(event)) {
            LoginTries.INSTANCE.failedOverSftp(event.remoteIp(), SftpLoginEvents.namesNobody(event));
        }
        if (SiteProbes.SECRET_FILE.equals(event.type()) && HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            BanService.INSTANCE.secretFileAsked(event.remoteIp());
        }
        // Only literal IPs are scoreable ("local" and friends are never bannable).
        if (!SecurityEventTypes.DOMAIN_MISS.equals(event.type())
                && !SecurityEventClassification.isPositive(event.type())
                && IpLiterals.isLiteral(event.remoteIp())) {
            scoreVisitor(scorer, event.remoteIp(), event.type(), event.detail());
        }
    }

    /**
     * What sshd told of a visitor that failed to sign in: scored, and its shared reputation looked up as a web
     * visitor's is.
     *
     * AIDEV-NOTE: over another server's verdict the address is refused everything; over spam or sign-ins reported there
     * the sites alone refuse it ({@link BanScope#WEB}), whichever door it was looked up at.
     */
    public static void failedAtSsh(@NonNull String type, @NonNull String ip) {
        ReputationBanPolicy.INSTANCE.noteVisitor(ip);
        scoreVisitor(SCORER, ip, type, null);
    }

    /** What sshd's journal says of logins: those that failed are counted, and who signed in is known from then on. */
    static final class SshLogins implements SshAuthWatcher.Logins {

        @Override
        public void failed(SshAuthLine.@NonNull Signal line, @NonNull Instant at, boolean live) {
            LoginTries.INSTANCE.failed(line, at, live);
            if (!live) {
                SshSignIns.INSTANCE.reaches(at);
            }
        }

        @Override
        public void left(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live) {
            LoginTries.INSTANCE.left(connection, at, live);
        }

        @Override
        public void signedIn(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live) {
            LoginTries.INSTANCE.gotIn(connection, at);
            if (live) {
                KnownPeople.INSTANCE.signedInAtServer(connection.ip());
            }
        }

        @Override
        public void signedInAs(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at, boolean live) {
            SshSignIns.INSTANCE.signedIn(signIn, at, live);
        }

        @Override
        public void signedInBefore(@NonNull Map<String, LocalDate> lastDays) {
            KnownPeople.INSTANCE.signedInAtServer(lastDays);
        }

        @Override
        public void pastKnown() {
            LoginTries.INSTANCE.signInsKnown();
            SshSignIns.INSTANCE.pastKnown();
        }
    }

    /**
     * Scores an event some part of this server saw a visitor set off; one of this installation's own addresses
     * ({@link ProtectedVisitors}) and a verified crawler ({@link VisitorFacts}) score nothing, whichever part saw it.
     */
    static void scoreVisitor(@NonNull ThreatScorer scorer, @NonNull String ip, @NonNull String type,
                             @Nullable Map<String, String> detail) {
        if (!ProtectedVisitors.protects(ip) && !VisitorFacts.INSTANCE.isVerifiedAgent(ip)) {
            scorer.recordEvent(ip, type, detail);
        }
    }
}
