package be.elevenways.hohenheim.server.proxy.auth;

import be.elevenways.hohenheim.auth.SiteAuthDecision;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.http.ExchangeRateLimits;
import be.elevenways.zenit.server.security.SecureTokens;
import io.undertow.server.HttpServerExchange;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * The Basic credentials one gate or access rule found right a moment ago, and the ones it verifies now. A browser sends
 * them with every request of a page: a right pair is verified once and remembered for {@link #REMEMBERED_MILLIS}, and
 * requests bringing the same pair while it is verified wait for that one answer.
 *
 * AIDEV-NOTE: without the second half the first page after the memory ended verified its pair once per picture, sixteen
 * times 64 MiB at once (robbedoes ran out of memory on it, 2026-12-31). Remembering alone never helped there: every
 * one of those requests came before the first was verified.
 *
 * AIDEV-NOTE: a pair is kept as a digest under a secret of this object's own, never as text, and the object lives with
 * the compiled rule or gate: a changed password is another object, which remembers nothing. A verification that runs
 * first spends a {@link ProxyAuthThrottle} token of its client; one that is waited for costs nobody anything.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VerifiedCredentials {

    /** How long one verified pair skips its verification. */
    private static final long REMEMBERED_MILLIS = 60_000;

    /** How many pairs are remembered; the least recently used goes past it. */
    private static final int REMEMBERED_MOST = 256;

    /** After how many seconds a client may ask again when no verification could run. */
    private static final long BUSY_RETRY_SECONDS = 5;

    private final @NonNull String secret = SecureTokens.randomToken(16);
    private final Cache<String, Boolean> right = new Cache<>(REMEMBERED_MOST, REMEMBERED_MILLIS);
    private final Map<String, CompletableFuture<Answer>> running = new ConcurrentHashMap<>();

    /** What one presented pair was found to be. */
    public enum Verdict {
        /** It is right. */
        RIGHT,
        /** It is wrong. */
        WRONG,
        /** Not verified: its client asked too often. */
        THROTTLED,
        /** Not verified: too many passwords are verified at once. */
        BUSY
    }

    /**
     * One pair's answer.
     *
     * @param retryAfter after how many seconds the client may ask again; 0 for a pair that was verified
     */
    public record Answer(@NonNull Verdict verdict, long retryAfter) {

        /**
         * @return the answer to a pair nothing was decided about (429, 503), its Retry-After set on the exchange; null
         *         for a pair that was verified
         */
        public @Nullable SiteAuthDecision undecided(@NonNull HttpServerExchange exchange) {
            return switch (this.verdict) {
                case RIGHT, WRONG -> null;
                case THROTTLED -> ProxyAuthThrottle.refusal(exchange, this.retryAfter);
                case BUSY -> {
                    ExchangeRateLimits.stampRetryAfter(exchange, this.retryAfter);
                    yield SiteAuthDecision.deny(503,
                        "The server is busy, so your password was not checked. Try again in a moment.");
                }
            };
        }
    }

    /** @return the pair as this object knows it, a digest that says nothing elsewhere */
    public @NonNull String keyOf(@NonNull String username, @NonNull String password) {
        return ProxySessionSupport.binding(this.secret, username, password);
    }

    /**
     * Judges one presented pair, verifying it only when it is neither remembered nor being verified.
     *
     * @param key    {@link #keyOf} the pair
     * @param verify verifies the pair, whoever presents it
     */
    public @NonNull Answer judge(@NonNull HttpServerExchange exchange, int siteId, @NonNull String key,
                                 @NonNull BooleanSupplier verify) {
        while (true) {
            if (this.right.get(key) != null) {
                return new Answer(Verdict.RIGHT, 0);
            }
            CompletableFuture<Answer> mine = new CompletableFuture<>();
            CompletableFuture<Answer> other = this.running.putIfAbsent(key, mine);
            if (other == null) {
                Answer found = null;
                try {
                    // One that ended between the two looks above is remembered by now.
                    found = this.right.get(key) != null ? new Answer(Verdict.RIGHT, 0)
                        : this.verified(exchange, siteId, key, verify);
                    return found;
                } finally {
                    this.running.remove(key, mine);
                    mine.complete(found);
                }
            }
            Answer shared = other.join();
            // Another client's spent budget says nothing of this one, nor does a verification that broke off.
            if (shared != null && shared.verdict() != Verdict.THROTTLED) {
                return shared;
            }
        }
    }

    private @NonNull Answer verified(@NonNull HttpServerExchange exchange, int siteId, @NonNull String key,
                                     @NonNull BooleanSupplier verify) {
        Long retryAfter = ProxyAuthThrottle.spendFor(exchange, siteId);
        if (retryAfter != null) {
            return new Answer(Verdict.THROTTLED, retryAfter);
        }
        try {
            if (!verify.getAsBoolean()) {
                return new Answer(Verdict.WRONG, 0);
            }
        } catch (DomainRefusal refused) {
            if (!refused.is(ZenitRefusalReason.SERVER_OVERLOADED)) {
                throw refused;
            }
            return new Answer(Verdict.BUSY, BUSY_RETRY_SECONDS);
        }
        this.right.set(key, Boolean.TRUE);
        return new Answer(Verdict.RIGHT, 0);
    }
}
