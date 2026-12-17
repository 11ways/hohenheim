package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.security.SshPublicKey;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The key pair the next Borg storage is added with, and the passphrases of repositories Hohenheim created before a
 * storage held them: kept encrypted on the controller's identity row, taken by the save that uses them.
 *
 * AIDEV-NOTE: the pair exists before the storage does, so a person (or an assistant) adds its public half at the
 * repository's server, then tests and saves; the next storage gets a new pair. A storage given a key of its own never
 * touches it. The design placed it in a hidden secret setting (backup.next_repository_key); no setting can be written
 * by the program and kept across a restart outside the first-run lane, so it lives on the installation's one row.
 *
 * AIDEV-NOTE: a passphrase made for a repository is stored here, under the repository's address, BEFORE
 * {@code borg init} runs, and stays until a storage of that address holding it is saved: a Save failing after the
 * init leaves a repository only that passphrase opens, and the next Save of the address attaches with it. One per
 * address, never overwritten, so two storages half-made at once never lose either.
 *
 * AIDEV-NOTE: a Save asks both before its write's transaction opens (cms BackupTargetSaves), so each is committed on
 * its own at once, before {@code borg init} runs: a Hohenheim that dies in the middle of a Save leaves the passphrase
 * of any repository it made. A caller inside a transaction (none today) would see it rolled back with a refused save:
 * the key a refusal names, or the passphrase of a repository the Save created, would go with it, so each is written
 * again, on its own, once that transaction ended without a confirmed commit ({@link #keptThroughRollback}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgKeys {

    private BorgKeys() {
    }

    /** @return the pending private key, made and stored now when there is none */
    public static synchronized @NonNull String pendingPrivateKey() {
        Row identity = identity();
        String held = textOf(identity.get(ControllerIdentityModel.NEXT_REPOSITORY_KEY));
        if (held != null) {
            return held;
        }
        String made = SshKeyPair.generate("hohenheim-" + ControllerIdentity.token()).privateKey();
        keptThroughRollback(() -> storeKey(made));
        return made;
    }

    /** Stores a made key as the pending one when none is pending. */
    private static synchronized void storeKey(@NonNull String made) {
        Row identity = identity();
        if (textOf(identity.get(ControllerIdentityModel.NEXT_REPOSITORY_KEY)) == null) {
            identity.set(ControllerIdentityModel.NEXT_REPOSITORY_KEY, made);
            Models.get(ControllerIdentityModel.class).save(identity);
        }
    }

    /** @return the public half of the pending key, made now when there is none */
    public static @NonNull SshPublicKey pendingPublicKey() {
        return publicOf(pendingPrivateKey());
    }

    /** Takes the pending key out when {@code privateKey} is it: a saved storage holds it from now on. */
    public static synchronized void taken(@NonNull String privateKey) {
        Row identity = identity();
        if (privateKey.equals(textOf(identity.get(ControllerIdentityModel.NEXT_REPOSITORY_KEY)))) {
            identity.set(ControllerIdentityModel.NEXT_REPOSITORY_KEY, null);
            Models.get(ControllerIdentityModel.class).save(identity);
        }
    }

    /** @return the passphrase kept for a repository Hohenheim creates at that address, made and stored now if none */
    public static synchronized @NonNull String pendingPassphrase(@NonNull BorgAddress address) {
        Row identity = identity();
        Map<String, Object> held = passphrases(identity);
        String kept = textOf(held.get(address.spelled()));
        if (kept != null) {
            return kept;
        }
        String made = SecureTokens.wordPassphrase(BorgRepository.PASSPHRASE_WORDS);
        keptThroughRollback(() -> storePassphrase(address, made));
        return made;
    }


    /**
     * Keeps a passphrase a person gave for a repository a Save is about to create at that address, as a made one is
     * kept, when none is kept there: committed before {@code borg init}, taken by the save that holds it.
     */
    public static synchronized void keepPassphrase(@NonNull BorgAddress address, @NonNull String given) {
        keptThroughRollback(() -> storePassphrase(address, given));
    }
    /** Stores a made passphrase under its address when none is kept there. */
    private static synchronized void storePassphrase(@NonNull BorgAddress address, @NonNull String made) {
        Row identity = identity();
        Map<String, Object> held = passphrases(identity);
        if (textOf(held.get(address.spelled())) != null) {
            return;
        }
        Map<String, Object> next = new LinkedHashMap<>(held);
        next.put(address.spelled(), made);
        identity.set(ControllerIdentityModel.NEXT_REPOSITORY_PASSPHRASES, new Dry().toJson(next));
        Models.get(ControllerIdentityModel.class).save(identity);
    }

    /** Writes now, and once more on its own when the transaction it ran in ends without a confirmed commit. */
    private static void keptThroughRollback(@NonNull Runnable write) {
        write.run();
        Models.get(ControllerIdentityModel.class).getResolvedDatasource().afterTransactionOutcome(committed -> {
            if (!committed) {
                write.run();
            }
        });
    }

    /** @return the passphrase kept for a repository Hohenheim created at that address, null for none */
    public static synchronized @Nullable String heldPassphrase(@NonNull BorgAddress address) {
        return textOf(passphrases(identity()).get(address.spelled()));
    }

    /** Takes the kept passphrase of that address out when {@code passphrase} is it: a saved storage holds it now. */
    public static synchronized void passphraseTaken(@NonNull BorgAddress address, @NonNull String passphrase) {
        Row identity = identity();
        Map<String, Object> held = new LinkedHashMap<>(passphrases(identity));
        if (!passphrase.equals(textOf(held.get(address.spelled())))) {
            return;
        }
        held.remove(address.spelled());
        identity.set(ControllerIdentityModel.NEXT_REPOSITORY_PASSPHRASES, held.isEmpty() ? null
            : new Dry().toJson(held));
        Models.get(ControllerIdentityModel.class).save(identity);
    }

    /** @return the kept passphrases by address */
    private static @NonNull Map<String, Object> passphrases(@NonNull Row identity) {
        String json = textOf(identity.get(ControllerIdentityModel.NEXT_REPOSITORY_PASSPHRASES));
        return json == null ? Map.of() : RawValues.map(new Dry().parse(json));
    }

    /**
     * @return the public half of an OpenSSH private key
     * @throws IllegalArgumentException when the text is no OpenSSH private key file
     */
    public static @NonNull SshPublicKey publicOf(@NonNull String privateKey) {
        SshPublicKey key = SshKeyPair.publicOf(privateKey);
        if (key == null) {
            throw new IllegalArgumentException("Not an OpenSSH private key");
        }
        return key;
    }

    private static @NonNull Row identity() {
        int id = ControllerIdentity.recordId();
        return Objects.requireNonNull(Models.get(ControllerIdentityModel.class).findById(id),
            "the controller identity row was read a moment ago");
    }

    private static @Nullable String textOf(@Nullable Object value) {
        String text = value instanceof Secret secret ? secret.reveal() : value == null ? null : String.valueOf(value);
        return text == null || text.isBlank() ? null : text;
    }
}
