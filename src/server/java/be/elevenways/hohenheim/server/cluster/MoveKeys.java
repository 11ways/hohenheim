package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * The keys of one move between servers: each server's half of an X25519 agreement, and what the shared secret derives
 * (the archive's key, the key proving the source holds its half).
 *
 * AIDEV-NOTE: the master relays both public halves and the ticket, and nothing else of the move: what a master, or
 * anyone reading its traffic, sees opens no archive and proves nothing to the target. The ticket is the derivation's
 * salt, so every move has its own keys whatever two servers move between them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MoveKeys {

    private static final String AGREEMENT = "X25519";

    private static final byte[] INFO = "hohenheim app move v1".getBytes(StandardCharsets.UTF_8);

    private MoveKeys() {
    }

    /** One server's half of a move's agreement. */
    record Half(@NonNull PrivateKey own, @NonNull String wire) {
    }

    /** What both servers derive from one move's agreement. */
    record Derived(byte @NonNull [] archiveKey, byte @NonNull [] proofKey) {

        /** @return the keys the move's archive is written and read under */
        @NonNull BackupKeys archive(@NonNull String ticket) {
            return BackupKeys.single("move-" + SecureTokens.sha256Hex(ticket).substring(0, 16),
                new SecretKeySpec(this.archiveKey, "AES"));
        }

        /** @return the proof of holding this move's keys, over {@code what} */
        @NonNull String proof(@NonNull String what) {
            return SecureTokens.hex(SecureTokens.hmacSha256(this.proofKey, what.getBytes(StandardCharsets.UTF_8)));
        }
    }

    /** @return a fresh half, its public key as the wire carries it */
    static @NonNull Half half() {
        try {
            KeyPair pair = KeyPairGenerator.getInstance(AGREEMENT).generateKeyPair();
            return new Half(pair.getPrivate(), Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(AGREEMENT + " unavailable", missing);
        }
    }

    /** @return what this half and the other's public key derive, null for a public key that cannot be read */
    static @Nullable Derived derive(@NonNull PrivateKey own, @Nullable String otherWire, @NonNull String ticket) {
        if (otherWire == null) {
            return null;
        }
        try {
            PublicKey other = KeyFactory.getInstance(AGREEMENT)
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(otherWire)));
            KeyAgreement agreement = KeyAgreement.getInstance(AGREEMENT);
            agreement.init(own);
            agreement.doPhase(other, true);
            byte[] secret = agreement.generateSecret();
            byte[] derived = KDF.getInstance("HKDF-SHA256").deriveData(HKDFParameterSpec.ofExtract()
                .addIKM(secret).addSalt(ticket.getBytes(StandardCharsets.UTF_8)).thenExpand(INFO, 64));
            Arrays.fill(secret, (byte) 0);
            return new Derived(Arrays.copyOfRange(derived, 0, 32), Arrays.copyOfRange(derived, 32, 64));
        } catch (GeneralSecurityException | IllegalArgumentException unreadable) {
            return null;
        }
    }
}
