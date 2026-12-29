package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How a running app is held still for the instant its folders are snapshotted, for a backup or a snapshot: the one
 * vocabulary a backup records, its read and an app's read say.
 *
 * AIDEV-NOTE: an app keeps running only where somebody said it may: its game package, by how to pause its writing (or
 * that it writes nothing a snapshot could tear), or a person, by its own setting (BackupWhileRunning), who accepts
 * what a power cut leaves: weaker than a stopped app's files, and never assumed. Any other is stopped for the instant
 * and started again. The archive is made from the read-only snapshot after it is let go, whichever.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SnapshotPause {

    /** Its package says it writes nothing a snapshot could tear: snapshotted as it runs. */
    LIVE("live"),

    /** Its package's lines pause its writing for the instant and resume it after. */
    PAUSED_SAVING("paused_saving"),

    /** Its own setting has it copied while it runs ({@link BackupWhileRunning}): nothing pauses its writing. */
    WHILE_RUNNING("while_running"),

    /** It says nothing of how it is held still: stopped for the instant and started again. */
    STOPPED("stopped");

    private final String token;

    SnapshotPause(@NonNull String token) {
        this.token = token;
    }

    /** @return the token a backup's summary stores */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the member a backup's summary stored, null for none or one this build does not know */
    public static @Nullable SnapshotPause forToken(@Nullable Object token) {
        return StoredEnum.fromStored(values(), pause -> pause.token, Texts.stringOrNull(token),
            "snapshot pause", "a backup's summary");
    }

    /**
     * @param declared what the app's package says of a snapshot, null for nothing; it wins, being the safer of the two
     * @param chosen   whether the app's own setting has it copied while it runs ({@link BackupWhileRunning#chosenFor})
     * @return how the app is held still
     */
    public static @NonNull SnapshotPause declaredBy(GamePackage.@Nullable Snapshot declared, boolean chosen) {
        if (declared != null) {
            return declared.pauses() ? PAUSED_SAVING : LIVE;
        }
        return chosen ? WHILE_RUNNING : STOPPED;
    }

    /** @return how the app's backups and snapshots are taken, as its read says it */
    public @NonNull Microcopy how(GamePackage.@Nullable Snapshot declared) {
        Microcopy how = HohenheimMicrocopy.INSTANCE_BACKUP.of("snapshot_how_" + this.token);
        return declared == null ? how : how.withArg("before", String.join(", ", declared.before()))
            .withArg("after", String.join(", ", declared.after()));
    }
}
