package be.elevenways.hohenheim.server.backup;

import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import org.checkerframework.checker.nullness.qual.NonNull;

import javax.crypto.SecretKey;
import java.util.Objects;

/**
 * The keys an artifact is written and read under: the field-encryption keyring for everything stored, or one key of
 * its own for an archive that only travels (a move between servers, which no keyring of either server may open).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface BackupKeys {

    /** @return the id stamped into an artifact written now */
    @NonNull String activeKeyId();

    /** @return the key an artifact is written under now */
    @NonNull SecretKey activeKey();

    /** @return whether an artifact stamped with this id can be read */
    boolean containsKey(@NonNull String id);

    /** @return the key of that id; asked only after {@link #containsKey} said yes */
    @NonNull SecretKey keyById(@NonNull String id);

    /** @return the keyring's keys */
    static @NonNull BackupKeys of(@NonNull EncryptionKeyring keyring) {
        Objects.requireNonNull(keyring, "keyring");
        return new BackupKeys() {
            @Override
            public @NonNull String activeKeyId() {
                return keyring.activeKeyId();
            }

            @Override
            public @NonNull SecretKey activeKey() {
                return keyring.activeKey();
            }

            @Override
            public boolean containsKey(@NonNull String id) {
                return keyring.containsKey(id);
            }

            @Override
            public @NonNull SecretKey keyById(@NonNull String id) {
                return keyring.keyById(id);
            }
        };
    }

    /** @return the one key {@code key} under {@code id}, and no other */
    static @NonNull BackupKeys single(@NonNull String id, @NonNull SecretKey key) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(key, "key");
        return new BackupKeys() {
            @Override
            public @NonNull String activeKeyId() {
                return id;
            }

            @Override
            public @NonNull SecretKey activeKey() {
                return key;
            }

            @Override
            public boolean containsKey(@NonNull String asked) {
                return id.equals(asked);
            }

            @Override
            public @NonNull SecretKey keyById(@NonNull String asked) {
                if (!id.equals(asked)) {
                    throw new IllegalArgumentException("No key " + asked);
                }
                return key;
            }
        };
    }
}
