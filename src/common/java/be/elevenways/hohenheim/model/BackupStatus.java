package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The status vocabulary of every artifact a backup target holds (an instance backup, a database dump); each member
 * states whether an artifact in it can be restored.
 *
 * AIDEV-NOTE: ONE home for both ledgers. A row goes COMPLETE only after the target confirmed the committed
 * artifact's sha256, so the two models share the meaning as well as the words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum BackupStatus {

    /** The artifact is being built or uploaded. */
    UPLOADING("uploading", "Uploading", "cloud-arrow-up", ColorHue.BLUE),

    /**
     * Sent, or nearly, when its storage stopped answering: whether it lies there whole is not known, so it is neither
     * kept as a backup nor removed until the storage answered (UploadLedger.lookAgain).
     */
    UNCHECKED("unchecked", "Waiting for its check", "hourglass-half", ColorHue.YELLOW),

    /** Committed on the target and verified end to end. */
    COMPLETE("complete", "Complete", "circle-check", ColorHue.GREEN),

    /**
     * Capture or upload failed; row kept as evidence. It names a key only while something may still lie under it,
     * which is removed once the storage answers (UploadLedger.sweepLeftovers).
     */
    FAILED("failed", "Failed", "circle-exclamation", ColorHue.RED),

    /**
     * Made and found once, no longer in its repository, and not removed by Hohenheim: said by a whole read of the
     * repository (BorgBackups.reconcile), never restorable again.
     */
    GONE("gone", "Not in the repository", "circle-question", ColorHue.GRAY);

    private final @NonNull String key;
    private final @NonNull String displayName;
    private final @NonNull String icon;
    private final @NonNull ColorHue color;

    BackupStatus(@NonNull String key, @NonNull String displayName, @NonNull String icon, @NonNull ColorHue color) {
        this.key = key;
        this.displayName = displayName;
        this.icon = icon;
        this.color = color;
    }

    /** The stored key this member round-trips through. */
    public @NonNull String key() {
        return this.key;
    }

    /** Whether an artifact in this status is committed and verified, so a restore may read it. */
    public boolean restorable() {
        return switch (this) {
            case COMPLETE -> true;
            case UPLOADING, UNCHECKED, FAILED, GONE -> false;
        };
    }

    /** Whether a row in this status is settled: no upload of it runs any more, so its artifact may be removed. */
    public boolean settled() {
        return switch (this) {
            case UNCHECKED, COMPLETE, FAILED, GONE -> true;
            case UPLOADING -> false;
        };
    }

    /** @return the member stored under this key, null for a blank or unknown one */
    public static @Nullable BackupStatus parse(@Nullable String key) {
        return StoredEnum.fromStored(values(), status -> status.key, key, "backup status", "a backup");
    }

    /** @return whether a ledger row in {@code status} naming {@code key} holds an artifact a restore may read */
    static boolean restorable(@Nullable String status, @Nullable String key) {
        BackupStatus parsed = parse(status);
        return parsed != null && parsed.restorable() && key != null && !key.isBlank();
    }

    /** @return the {@code status} column of a backup ledger, every member with its copy, failed by default */
    static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder("status");
        for (BackupStatus status : values()) {
            builder.value(status.key, value -> value.displayName(status.displayName).icon(status.icon)
                .label(HohenheimMicrocopy.BACKUP_STATUS.of(status.key)).color(status.color));
        }
        return builder.defaultValue(FAILED.key).label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("status")).build();
    }
}
