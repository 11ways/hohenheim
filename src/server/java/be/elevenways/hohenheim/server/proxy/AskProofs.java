package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.net.OwnRequestHeaders;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.security.SecureTokens;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The proof a check from outside carries in its ask of a cluster's own address, so the proxy that receives it keeps
 * the ask out of the site's traffic and access log: minted by the asker, verified and spent by the proxy.
 *
 * AIDEV-NOTE: a proof is {@code <round>.<nonce>.<mac>} in {@link #HEADER}: the round is the leader's minute, the nonce
 * 16 random bytes, the MAC HMAC-SHA256 (128 bits) over round, nonce and the asked host under the round's key. The
 * leader derives a round's key from its keyring (a purpose of its own, never field encryption's key) and hands the
 * keys of this round and the next two to every server it manages with the round's ask call, so a server holds a
 * round's key before any asker uses it; each server's proxy accepts a key it was told or one it derives itself. A
 * proof verifies only for the host it names, within two minutes of the round on the verifier's clock, and ONCE: a
 * replay is an ordinary request, counted and logged, and so is a forged, stale or unknown one. Nothing here ever
 * hides a request whose proof does not verify, and nothing changes how it is answered: the proof only tells the
 * counting to look away. The header is of Hohenheim's own family, so it never reaches an app (OwnHeaders).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AskProofs {

    /** The request header an ask's proof travels in. */
    public static final String HEADER = OwnRequestHeaders.PREFIX + "Ask";

    /** {@link #HEADER} as Undertow names it. */
    static final HttpString HEADER_NAME = new HttpString(HEADER);

    /** How many minutes a proof's round may lie from the verifier's minute, either way. */
    static final long WINDOW = 2;

    /** How many rounds' keys the leader hands out at once: this round's and the next ones. */
    static final int KEYS_AHEAD = 3;

    private static final String PURPOSE = "hohenheim_outside_ask";

    private static final int MAC_BYTES = 16;

    private static final int NONCE_BYTES = 16;

    /** Longer header values are refused before any work. */
    private static final int MAX_LENGTH = 128;

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private static final AttachmentKey<Boolean> PROVEN = AttachmentKey.create(Boolean.class);

    /** The round keys this server's master told it, by round. */
    private static final Map<Long, byte[]> TOLD = new ConcurrentHashMap<>();

    /** The nonces of the proofs this proxy accepted, with their round: each is accepted once. */
    private static final Map<String, Long> SPENT = new ConcurrentHashMap<>();

    private AskProofs() {
    }

    /**
     * What an asker mints the proofs of one round with.
     *
     * @param round the round's minute (epoch minutes)
     */
    public record Minter(long round, byte @NonNull [] key) {

        /** @return a fresh proof of an ask of {@code host} */
        public @NonNull String proofFor(@NonNull String host) {
            String body = this.round + "." + ENCODER.encodeToString(SecureTokens.randomBytes(NONCE_BYTES));
            return body + "." + mac(this.key, body, host);
        }

        @Override
        public @NonNull String toString() {
            return "Minter[round " + this.round + ", key withheld]";
        }
    }

    /** @return the round a moment falls in: its minute since the epoch */
    public static long roundOf(@NonNull Instant at) {
        return Math.floorDiv(at.getEpochSecond(), 60);
    }

    /** @return the minter of a round this server leads, null where it holds no keyring */
    public static @Nullable Minter leading(long round) {
        byte[] key = derived(round);
        return key == null ? null : new Minter(round, key);
    }

    /** @return the keys a leader hands its servers with a round: this round's and the next, base64url by round */
    public static @NonNull Map<String, Object> handed(long round) {
        Map<String, Object> keys = new LinkedHashMap<>();
        for (long each = round; each < round + KEYS_AHEAD; each++) {
            byte[] key = derived(each);
            if (key != null) {
                keys.put(String.valueOf(each), ENCODER.encodeToString(key));
            }
        }
        return keys;
    }

    /**
     * Keeps the keys a master handed with a round and forgets those out of every proof's window.
     *
     * @param handed the call's {@code proof_keys}, as {@link #handed} made them; anything unreadable is left out
     * @return the minter of the round the call names, null when it names none or handed none of its key
     */
    public static @Nullable Minter told(@Nullable Object round, @Nullable Object handed) {
        long now = roundOf(Now.instant());
        TOLD.keySet().removeIf(kept -> Math.abs(kept - now) > WINDOW + KEYS_AHEAD);
        if (handed instanceof Map<?, ?> keys) {
            for (Map.Entry<?, ?> key : keys.entrySet()) {
                Long at = number(key.getKey());
                byte[] bytes = key.getValue() instanceof String text ? decoded(text) : null;
                if (at != null && bytes != null && bytes.length == 32 && Math.abs(at - now) <= WINDOW + KEYS_AHEAD) {
                    TOLD.put(at, bytes);
                }
            }
        }
        Long asked = round instanceof Number number ? number.longValue() : null;
        byte[] key = asked == null ? null : TOLD.get(asked);
        return key == null ? null : new Minter(asked, key);
    }

    /**
     * Whether the exchange is a check's own ask of {@code hostname}: its proof verifies and was not spent before. Read
     * once per exchange; a later reading answers the first.
     *
     * @param hostname the host the proxy routes it by
     */
    public static boolean proven(@NonNull HttpServerExchange exchange, @NonNull String hostname) {
        Boolean known = exchange.getAttachment(PROVEN);
        if (known == null) {
            known = proves(exchange.getRequestHeaders().getFirst(HEADER_NAME), hostname, Now.instant());
            exchange.putAttachment(PROVEN, known);
        }
        return known;
    }

    /** @return whether the exchange was read as a check's own ask; false when it was not read */
    static boolean wasProven(@NonNull HttpServerExchange exchange) {
        return Boolean.TRUE.equals(exchange.getAttachment(PROVEN));
    }

    /** @return whether {@code proof} proves an ask of {@code hostname} at {@code now}, spending it when it does */
    static boolean proves(@Nullable String proof, @NonNull String hostname, @NonNull Instant now) {
        if (proof == null || proof.length() > MAX_LENGTH) {
            return false;
        }
        String[] parts = proof.split("\\.", -1);
        Long round = parts.length == 3 ? number(parts[0]) : null;
        long minute = roundOf(now);
        if (round == null || Math.abs(round - minute) > WINDOW) {
            return false;
        }
        String body = parts[0] + "." + parts[1];
        if (!matches(TOLD.get(round), body, hostname, parts[2])
                && !matches(derived(round), body, hostname, parts[2])) {
            return false;
        }
        if (!SPENT.isEmpty()) {
            SPENT.values().removeIf(kept -> kept < minute - WINDOW);
        }
        return SPENT.putIfAbsent(parts[1], round) == null;
    }

    private static boolean matches(byte @Nullable [] key, @NonNull String body, @NonNull String host,
                                   @NonNull String presented) {
        return key != null && MessageDigest.isEqual(mac(key, body, host).getBytes(StandardCharsets.US_ASCII),
            presented.getBytes(StandardCharsets.US_ASCII));
    }

    private static @NonNull String mac(byte @NonNull [] key, @NonNull String body, @NonNull String host) {
        byte[] full = SecureTokens.hmacSha256(key, (body + "." + host).getBytes(StandardCharsets.UTF_8));
        return ENCODER.encodeToString(Arrays.copyOf(full, MAC_BYTES));
    }

    /** @return this server's own key of a round, null where it holds no keyring */
    private static byte @Nullable [] derived(long round) {
        EncryptionKeyring ring;
        try {
            ring = FieldEncryption.requireKeyring();
        } catch (IllegalStateException | UncheckedIOException none) {
            return null;
        }
        return SecureTokens.hmacSha256(ring.purposeKey(ring.activeKeyId(), PURPOSE).getEncoded(),
            ("round:" + round).getBytes(StandardCharsets.UTF_8));
    }

    private static byte @Nullable [] decoded(@NonNull String text) {
        try {
            return DECODER.decode(text);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    private static @Nullable Long number(@Nullable Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        // At most 18 digits: a longer run of digits can pass Long's range and must read as no number, not throw.
        if (!(value instanceof String text) || text.isEmpty() || text.length() > 18) {
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return null;
            }
        }
        return Long.parseLong(text);
    }
}
