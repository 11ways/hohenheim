package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.security.SecurityReportEnv;
import be.elevenways.hohenheim.server.security.SharedReports;
import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.RefusedFeed;
import be.elevenways.spamservice.client.ServiceStatus;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.spamservice.client.SpamserviceTransport;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.security.SecurityEventSinks;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE one way Hohenheim speaks to a spam service (board FO138): at an address, with a key. Its own app and one at an
 * address end here alike; {@link SpamserviceUse} only says who made the address and the key.
 *
 * AIDEV-NOTE: every exchange rides core's pinned fetcher. One at an address was given in the panel, so it reaches the
 * public internet, or the private networks once {@link HohenheimSettings.Security#SPAMSERVICE_PRIVATE_NETWORKS} is on,
 * never this host; its own app is on this server's loopback, an address Hohenheim made itself, so it rides the
 * framework's trusted-local guard ({@link OutboundUrlGuard#ANY_ADDRESS}) for http only. That is the declared
 * exception of the outbound home, never a private is-public check.
 *
 * AIDEV-NOTE: this replaced the child-process supervisor (SpamserviceManager) of before board FO138: Hohenheim no longer
 * runs a process of its own beside its apps; its own spam service IS an app (SpamserviceApp), started and stopped on
 * its page like any other.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceConnection {

    public static final String INSTALLATION_EXTERNAL_ID = "hohenheim:installation";
    public static final String SITE_EXTERNAL_ID_PREFIX = "hohenheim:site:";
    public static final String EVENTS_PATH = "/v1/events";
    /** The path of the reputation lookups, the use the client's own cache hides from its callers. */
    static final String REPUTATION_PATH = "/v1/reputation";

    /** The oldest management API this Hohenheim speaks, as the spam service names it ("v1"). */
    public static final int NEEDED_MANAGEMENT_API = 1;

    /** How long a test, a save and a connect wait for the service: the screen says this number. */
    public static final Duration ANSWER_WITHIN = Duration.ofSeconds(5);

    /** How a connect that found no answer is asked again. */
    static final Backoff RETRY = Backoff.exponential(Duration.ofSeconds(5), 2, Duration.ofMinutes(5));

    /** How the client reaches the service; a test answers the spam service's real wire here. */
    public static final PlatformSeam<Dialer> DIALER = PlatformSeam.withDefault(Dialer.class,
        SpamserviceConnection::dial);

    private static final SpamserviceConnection INSTANCE = new SpamserviceConnection();

    private final Object lock = new Object();
    private final JobRunner lane = JobRunner.createDaemonSerial("spamservice-connection",
        JobRunner.CallerContext.DETACHED);

    private volatile boolean booted;
    private volatile @Nullable SpamserviceClient client;
    private volatile @Nullable String baseUrl;
    private volatile @Nullable String reportingKey;
    private volatile @Nullable Long lastAnsweredAt;
    private volatile @Nullable Long lastTriedAt;
    private volatile @Nullable Answer lastFailure;
    private volatile @Nullable Tried lastTest;
    private final Map<SpamserviceUses, Long> lastUses = new ConcurrentHashMap<>();
    private volatile @Nullable Integer ownAppInUse;
    private volatile List<RefusedFeed> refusedFeeds = List.of();
    private int attempts;
    private long generation;
    private @Nullable ScheduledJob retry;
    private SecurityEventSinks.@Nullable RemoteOverride sink;

    private SpamserviceConnection() {
    }

    public static @NonNull SpamserviceConnection get() {
        return INSTANCE;
    }

    /**
     * @return the app Hohenheim uses as its own spam service, as the last connect read it (the Apps list's line, read
     *         per row without a query); null while it uses none of its own
     */
    public @Nullable Integer ownAppInUse() {
        return this.ownAppInUse;
    }

    /** One exchange with the service: the guard it rides, the request, the answer. */
    @FunctionalInterface
    public interface Dialer {

        SpamserviceTransport.@NonNull Answer dial(@NonNull OutboundUrlGuard guard, @NonNull HttpMethod method,
                                                 @NonNull String url, @NonNull Map<String, String> headers,
                                                 @Nullable String body, long timeoutMs) throws Exception;
    }

    /** Where the service is and how it is reached: its address, its key and the guard the address rides. */
    public record Target(@NonNull SpamserviceUse use, @NonNull String address, @NonNull String key,
                         @Nullable Integer instanceId) {

        /** @return the guard a dial to the address rides: the trusted-local one for its own app */
        public @NonNull OutboundUrlGuard guard() {
            return this.use.madeByHohenheim() ? OutboundUrlGuard.ANY_ADDRESS.forSchemes("http")
                : OutboundUrlGuard.optingIn(HohenheimSettings.Security.SPAMSERVICE_PRIVATE_NETWORKS)
                    .forSchemes("http", "https");
        }

        /** @return the address as the screen names it: its host, or for its own app nothing (the app is named) */
        public @NonNull String shownAs() {
            return hostOf(this.address);
        }

        @Override
        public @NonNull String toString() {
            // The key never leaves this record as text.
            return "Target[" + this.use.token() + ", " + this.address + "]";
        }
    }

    /**
     * What a spam service answered when asked: the four answers of the screen and of {@code spam_service_test}.
     *
     * @param speaks the management API version it speaks, for {@link Kind#TOO_OLD}
     * @param reason why no answer came, for {@link Kind#NO_ANSWER}
     */
    public record Answer(@NonNull Kind kind, @Nullable Integer speaks, @Nullable Unanswered reason) {

        /** The answers, in the order the screen lists them. */
        public enum Kind {
            ACCEPTS, REFUSES_KEY, NO_ANSWER, TOO_OLD;

            /** @return whether the service answered and may be used with this key */
            public boolean usable() {
                return switch (this) {
                    case ACCEPTS -> true;
                    case REFUSES_KEY, NO_ANSWER, TOO_OLD -> false;
                };
            }
        }

        static @NonNull Answer accepts() {
            return new Answer(Kind.ACCEPTS, null, null);
        }
    }

    /**
     * Why a spam service gave no answer, the closed set the screens and the tools word: never a request path or an
     * exception's text.
     *
     * AIDEV-NOTE: an exchange's failure is read off its kind, never its message: the pinned fetcher's outcome
     * ({@link Unreached}) in production, the plain transport's exception under a test's dial; one this set does not
     * know reads as {@link #NOT_REACHED}.
     */
    public enum Unanswered {
        /** Nothing listens at the address, or the connection was lost. */
        CONNECTION_REFUSED("reason_connection_refused"),
        /** It said nothing within {@link #ANSWER_WITHIN}. */
        NO_ANSWER_IN_TIME("reason_no_answer_in_time"),
        /** The address leads nowhere this Hohenheim may or can reach: no such name, a refused address, its TLS. */
        NOT_REACHED("reason_not_reached"),
        /** It answered, but with an error or with something that is no answer of a spam service. */
        ANSWERED_WITH_ERROR("reason_answered_with_error");

        private final String key;

        Unanswered(@NonNull String key) {
            this.key = key;
        }

        /** @return the key of its words in the spam service's scope */
        public @NonNull String key() {
            return this.key;
        }

        /** @return why the exchange failed, read off the failure and its causes */
        public static @NonNull Unanswered of(@NonNull Throwable failure) {
            for (Throwable at = failure; at != null; at = at.getCause()) {
                switch (at) {
                    case SpamserviceApiException api when api.status() != 0
                        || !TRANSPORT_ERROR.equals(api.code()) -> {
                        return ANSWERED_WITH_ERROR;
                    }
                    case Unreached unreached -> {
                        return of(unreached.outcome());
                    }
                    case ConnectException refused -> {
                        return CONNECTION_REFUSED;
                    }
                    case HttpTimeoutException late -> {
                        return NO_ANSWER_IN_TIME;
                    }
                    case SocketTimeoutException late -> {
                        return NO_ANSWER_IN_TIME;
                    }
                    case UnknownHostException nowhere -> {
                        return NOT_REACHED;
                    }
                    default -> {
                    }
                }
            }
            return NOT_REACHED;
        }

        /** @return why the pinned fetcher's exchange produced no answer */
        static @NonNull Unanswered of(@NonNull FetchOutcome outcome) {
            return switch (outcome) {
                case FetchOutcome.Fetched fetched -> ANSWERED_WITH_ERROR;
                case FetchOutcome.Redirected redirected -> ANSWERED_WITH_ERROR;
                case FetchOutcome.Refused refused -> NOT_REACHED;
                case FetchOutcome.Failed failed -> switch (failed.kind()) {
                    case CONNECT -> CONNECTION_REFUSED;
                    case TIMEOUT -> NO_ANSWER_IN_TIME;
                    case DNS, TLS -> NOT_REACHED;
                    case PROTOCOL, TOO_LARGE -> ANSWERED_WITH_ERROR;
                };
            };
        }
    }

    /** The client library's code of an exchange that failed before any answer. */
    private static final String TRANSPORT_ERROR = "transport_error";

    /**
     * An exchange the pinned fetcher answered with no response: its outcome, whose reason names at most an origin and
     * a category (FetchOutcome), so the message may reach a log.
     */
    static final class Unreached extends IOException {

        private final transient FetchOutcome outcome;

        Unreached(@NonNull FetchOutcome outcome) {
            super(String.valueOf(outcome));
            this.outcome = outcome;
        }

        @NonNull FetchOutcome outcome() {
            return this.outcome;
        }
    }

    /**
     * The last answer a test or a save asked for, as the screen draws it under its buttons.
     *
     * @param shownAs the address or app it asked, as the screen names it
     * @param at      when it asked
     */
    public record Tried(@NonNull Answer answer, @NonNull String shownAs, long at) {
    }

    /**
     * What the screens and the tools say about the connection now.
     *
     * @param lastFailure what the last connect was answered while it did not connect, null after one that did
     */
    public record Snapshot(@Nullable SpamserviceUse use, @Nullable String address, @Nullable Integer instanceId,
                           boolean answering, @Nullable Long lastAnsweredAt, @Nullable Long lastTriedAt,
                           @Nullable Answer lastFailure, @Nullable Long keySetAt, @Nullable Tried lastTest,
                           @NonNull Map<SpamserviceUses, Long> lastUses) {

        /** @return whether a spam service is set at all */
        public boolean set() {
            return this.use != null;
        }

        /** @return whether one is set and does not answer now: the one statement every spam page shows */
        public boolean notAnswering() {
            return this.use != null && !this.answering;
        }
    }

    /** Queues the first connect at boot and returns. */
    public void boot() {
        synchronized (this.lock) {
            if (this.booted) {
                return;
            }
            this.booted = true;
        }
        reconnect();
    }

    /** Lets go of the service: no more retries, no sink. */
    public void shutdown() {
        synchronized (this.lock) {
            this.generation++;
            cancelRetryLocked();
        }
        disconnect();
        this.lane.shutdownNow();
    }

    /**
     * Connects again to what is stored now, in the background (after a save, a switch, a start of the app).
     *
     * @return completed once that connect ran (answered or not), for a caller that must read its outcome
     */
    public @NonNull CompletableFuture<Void> reconnect() {
        long requested;
        synchronized (this.lock) {
            requested = ++this.generation;
            cancelRetryLocked();
        }
        CompletableFuture<Void> ran = new CompletableFuture<>();
        this.lane.offer(() -> {
            try {
                connect(requested);
            } finally {
                ran.complete(null);
            }
        });
        return ran;
    }

    /** @return the client of the service in use while it answers, null otherwise */
    public @Nullable SpamserviceClient client() {
        return this.client;
    }

    /** @throws IllegalStateException while no spam service answers */
    public @NonNull SpamserviceClient requireClient() {
        SpamserviceClient available = this.client;
        if (available == null) {
            throw new IllegalStateException("No spam service answers");
        }
        return available;
    }

    /** @return the address of the service in use while it answers, null otherwise */
    public @Nullable String baseUrl() {
        return this.baseUrl;
    }

    /** @return the address reporters send events to, the stored one even while it does not answer yet */
    public @Nullable String reportingBaseUrl() {
        String answering = this.baseUrl;
        if (answering != null) {
            return answering;
        }
        Target target = target(installation());
        return target == null ? null : target.address();
    }

    /** @return the connection as the screens say it */
    public @NonNull Snapshot snapshot() {
        Row row = installation();
        SpamserviceUse use = SpamserviceInstallationModel.useOf(row);
        Target target = use == null ? null : target(row);
        Instant keySet = row == null ? null : row.get(SpamserviceInstallationModel.KEY_SET_AT);
        return new Snapshot(use, target == null ? null : target.address(),
            row == null ? null : row.get(SpamserviceInstallationModel.INSTANCE_ID),
            use != null && this.client != null, this.lastAnsweredAt, this.lastTriedAt, this.lastFailure,
            keySet == null ? null : keySet.toEpochMilli(), this.lastTest, Map.copyOf(this.lastUses));
    }

    /**
     * Asks the spam service in use now ({@link #test(Target)}) and keeps the answer for the screen; an accepting answer
     * while Hohenheim is not connected connects it again. Changes nothing stored.
     *
     * @return the answer, null when none is set (or its own app has no address yet)
     */
    public @Nullable Answer testInUse() {
        Target target = target();
        if (target == null) {
            return null;
        }
        Answer answer = test(target);
        tried(answer, target);
        if (answer.kind().usable() && this.client == null) {
            reconnect();
        }
        return answer;
    }

    /** Keeps what a test or a save of {@code target} was answered, for the screen. */
    public void tried(@NonNull Answer answer, @NonNull Target target) {
        this.lastTest = new Tried(answer, target.shownAs(), Now.millis());
    }

    /**
     * Asks a spam service whether it answers and accepts a key: its management status (the manager right) and the
     * installation's own client (the provisioner right), which takes the name of {@link SharedReports#clientName} there,
     * within {@link #ANSWER_WITHIN}. Changes nothing here.
     */
    public @NonNull Answer test(@NonNull Target target) {
        SpamserviceClient asked = clientOf(target);
        try {
            ServiceStatus status = asked.status();
            int speaks = versionOf(status.managementApi());
            if (speaks < NEEDED_MANAGEMENT_API) {
                return new Answer(Answer.Kind.TOO_OLD, speaks, null);
            }
            asked.ensureClient(INSTALLATION_EXTERNAL_ID, SharedReports.clientName(), true,
                installationReportingKey(target.key()));
            return Answer.accepts();
        } catch (SpamserviceApiException refused) {
            if (refused.status() == 401 || refused.status() == 403) {
                return new Answer(Answer.Kind.REFUSES_KEY, null, null);
            }
            return new Answer(Answer.Kind.NO_ANSWER, null, Unanswered.of(refused));
        } catch (RuntimeException unanswered) {
            return new Answer(Answer.Kind.NO_ANSWER, null, Unanswered.of(unanswered));
        }
    }

    /** @return the service in use now, as stored; null for none, or its own app that has no port yet */
    public @Nullable Target target() {
        return target(installation());
    }

    /** @return the target a row names, null for none, or for its own app that is gone or has no port or key yet */
    static @Nullable Target target(@Nullable Row row) {
        SpamserviceUse use = SpamserviceInstallationModel.useOf(row);
        if (use == null || row == null) {
            return null;
        }
        Integer instanceId = row.get(SpamserviceInstallationModel.INSTANCE_ID);
        Row app = use == SpamserviceUse.OWN ? SpamserviceApp.appOf(instanceId) : null;
        String address = switch (use) {
            case OWN -> app == null ? null : SpamserviceApp.addressOf(app);
            case ADDRESS -> row.get(SpamserviceInstallationModel.ADDRESS);
        };
        String key = switch (use) {
            case OWN -> app == null ? null : SpamserviceApp.keyOf(app);
            case ADDRESS -> row.get(SpamserviceInstallationModel.KEY);
        };
        return address == null || address.isBlank() || key == null || key.isBlank() ? null
            : new Target(use, address.strip(), key, instanceId);
    }

    /** @return whether a spam service is chosen, reached by now or not */
    public static boolean isChosen() {
        return SpamserviceInstallationModel.useOf(installation()) != null;
    }

    /** @return the one installation row, null before the first choice */
    static @Nullable Row installation() {
        return Models.get(SpamserviceInstallationModel.class).installation();
    }

    private void connect(long requested) {
        Row row = installation();
        this.ownAppInUse = SpamserviceInstallationModel.useOf(row) == SpamserviceUse.OWN && row != null
            ? row.get(SpamserviceInstallationModel.INSTANCE_ID) : null;
        Target target = target(row);
        if (target == null) {
            disconnect();
            synchronized (this.lock) {
                this.lastFailure = null;
                this.attempts = 0;
            }
            return;
        }
        this.lastTriedAt = Now.millis();
        Answer answer = test(target);
        synchronized (this.lock) {
            if (this.generation != requested) {
                return;
            }
        }
        if (!answer.kind().usable()) {
            failed(requested, answer);
            return;
        }
        String reporting = installationReportingKey(target.key());
        synchronized (this.lock) {
            if (this.generation != requested) {
                return;
            }
            this.client = clientOf(target);
            this.baseUrl = target.address();
            this.reportingKey = reporting;
            this.lastAnsweredAt = Now.millis();
            this.lastFailure = null;
            this.attempts = 0;
            if (this.sink == null) {
                this.sink = SecurityEventSinks.installManagedRemote(target.address() + EVENTS_PATH, reporting);
            } else {
                this.sink.replace(target.address() + EVENTS_PATH, reporting);
            }
        }
        SecurityReportEnv.reconcilePersistedReporters();
        VisitorCountries.serviceAnswers();
        this.askFeeds();
    }

    /**
     * Asks the spam service of its own which databases its sources refuse, when it connects and every hour. One at an
     * address is somebody else's to keep, whose own dashboard says it.
     */
    public void askFeeds() {
        SpamserviceClient asked = this.client;
        if (asked == null || this.ownAppInUse == null) {
            this.refusedFeeds = List.of();
            return;
        }
        try {
            this.refusedFeeds = asked.status().refusedFeeds();
        } catch (SpamserviceApiException unread) {
            // What it said before stands; that it does not answer is said of its own.
            Blast.log("SPAMSERVICE: which databases are refused was not read -", unread.getMessage());
        }
    }

    /** @return the databases the sources of its own spam service refuse, as it last said */
    public @NonNull List<RefusedFeed> refusedFeeds() {
        return this.refusedFeeds;
    }

    /**
     * Records that the service answered one of its uses just now: the state line's "last answered" and that use's own
     * time, for a use whose sender tells Hohenheim ({@link SpamserviceUses#learnsLastTime}).
     */
    public void answered(@NonNull SpamserviceUses use) {
        long now = Now.millis();
        this.lastAnsweredAt = now;
        if (use.learnsLastTime()) {
            this.lastUses.put(use, now);
        }
    }

    private void failed(long requested, @NonNull Answer reason) {
        disconnect();
        synchronized (this.lock) {
            if (this.generation != requested) {
                return;
            }
            this.lastFailure = reason;
            long wait = RETRY.delayAfter(++this.attempts).toMillis();
            this.retry = this.lane.schedule(() -> connect(requested), wait);
        }
    }

    private void disconnect() {
        synchronized (this.lock) {
            this.client = null;
            this.baseUrl = null;
            this.reportingKey = null;
            if (this.sink != null) {
                this.sink.close();
                this.sink = null;
            }
        }
    }

    private void cancelRetryLocked() {
        if (this.retry != null) {
            this.retry.cancel();
            this.retry = null;
        }
    }

    /**
     * @return a client of the target over the pinned fetcher, its guard the target's; a reputation lookup the service
     *         answered is recorded as that use's last time here, where the answer arrives (its cache answers no one)
     */
    static @NonNull SpamserviceClient clientOf(@NonNull Target target) {
        OutboundUrlGuard guard = target.guard();
        Dialer dialer = DIALER.require();
        return SpamserviceClient.builder(target.address(), target.key())
            .timeout(ANSWER_WITHIN.toMillis())
            .reputationTtl(reputationTtlMs())
            .transport((method, url, headers, body, timeoutMs) -> {
                SpamserviceTransport.Answer answer = dialer.dial(guard, method, url, headers, body, timeoutMs);
                if (answer.status() < 400 && URI.create(url).getPath().endsWith(REPUTATION_PATH)) {
                    INSTANCE.answered(SpamserviceUses.REPUTATION);
                }
                return answer;
            })
            .build();
    }

    /** The production exchange: core's pinned fetcher under the target's guard. */
    private static SpamserviceTransport.@NonNull Answer dial(@NonNull OutboundUrlGuard guard,
                                                            @NonNull HttpMethod method, @NonNull String url,
                                                            @NonNull Map<String, String> headers,
                                                            @Nullable String body, long timeoutMs)
            throws IOException {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        headers.forEach((name, value) -> fields.put(name, List.of(value)));
        FetchOutcome outcome = PinnedFetcher.builder(guard).deadline(Duration.ofMillis(Math.max(1, timeoutMs)))
            .build().fetch(new FetchRequest(method, url, fields,
                body == null ? null : body.getBytes(StandardCharsets.UTF_8)));
        if (outcome instanceof FetchOutcome.Fetched fetched) {
            return new SpamserviceTransport.Answer(fetched.status(),
                new String(fetched.body(), StandardCharsets.UTF_8));
        }
        throw new Unreached(outcome);
    }

    /** @return the version number of a management API name ("v1" is 1), 0 for one it cannot read */
    static int versionOf(@Nullable String api) {
        if (api == null) {
            return 0;
        }
        String digits = api.strip().startsWith("v") ? api.strip().substring(1) : api.strip();
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException unreadable) {
            return 0;
        }
    }

    /** @return the host an address names, the address itself when it names none */
    static @NonNull String hostOf(@NonNull String address) {
        try {
            String host = URI.create(address).getHost();
            return host == null ? address : host;
        } catch (IllegalArgumentException unreadable) {
            return address;
        }
    }

    public static @NonNull String siteExternalId(int siteId) {
        return SITE_EXTERNAL_ID_PREFIX + siteId;
    }

    /** @return the key the installation's own events are reported with, derived from the key in force */
    static @NonNull String installationReportingKey(@NonNull String key) {
        return "spam_" + SecureTokens.hmacSha256Hex(key, "hohenheim-installation-security-reporter-v1");
    }

    private static long reputationTtlMs() {
        Integer seconds = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.REPUTATION_TTL_SECONDS);
        return Math.max(1, seconds != null ? seconds
            : HohenheimSettings.Security.REPUTATION_TTL_SECONDS.getDefaultValue()) * 1000L;
    }
}
