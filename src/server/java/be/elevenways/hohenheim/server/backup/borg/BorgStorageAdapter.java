package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InputStream;
import java.util.List;
import java.util.Objects;

/**
 * A Borg repository opened as a storage: its check is the repository's Test ({@link BorgRepository#check}); it keeps
 * no files under keys, so every file verb refuses.
 *
 * AIDEV-NOTE: the kind says so ({@code keepsFiles()} false) and every reader of a storage's files asks that fact first
 * (HohenheimStorages.find answers nothing, BackupStorages refuses in words), so a file verb reaching this adapter is a
 * caller that skipped the fact: it fails loudly instead of pretending.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgStorageAdapter implements StorageAdapter {

    private final BorgRepository.@NonNull Settings settings;
    private final @NonNull OutboundUrlGuard guard;
    private volatile @Nullable String presented;

    BorgStorageAdapter(BorgRepository.@NonNull Settings settings, @NonNull OutboundUrlGuard guard) {
        this.settings = Objects.requireNonNull(settings, "settings cannot be null");
        this.guard = Objects.requireNonNull(guard, "guard cannot be null");
    }

    @Override
    public @NonNull StorageCheck check() {
        BorgRepository.Checked checked = BorgRepository.check(this.settings, this.guard);
        this.presented = checked.presented();
        return checked.check();
    }

    /** @return the key line the server showed the last check, null before one or when it did not answer */
    @Nullable String presentedHostKey() {
        return this.presented;
    }

    @Override
    public @NonNull StoredObject put(@NonNull String key, @NonNull InputStream data, @NonNull PutOptions options) {
        throw keepsNoFiles();
    }

    @Override
    public @NonNull InputStream get(@NonNull String key) {
        throw keepsNoFiles();
    }

    @Override
    public @Nullable StoredObject stat(@NonNull String key) {
        throw keepsNoFiles();
    }

    @Override
    public boolean exists(@NonNull String key) {
        throw keepsNoFiles();
    }

    @Override
    public void delete(@NonNull String key) {
        throw keepsNoFiles();
    }

    @Override
    public @NonNull List<String> list(@NonNull String keyPrefix) {
        throw keepsNoFiles();
    }

    private @NonNull UnsupportedOperationException keepsNoFiles() {
        return new UnsupportedOperationException("The Borg repository of storage '" + this.settings.storage()
            + "' keeps no files under keys");
    }
}
