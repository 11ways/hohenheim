package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.game.GameAsks;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GamePatterns;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * THE instant of a running app's folder snapshot, for a backup and a snapshot alike: how it was held still and for how
 * long, and its game package's pause around the snapshot itself.
 *
 * AIDEV-NOTE: the package's lines go through the console's writer (InstanceOperationHandlers.writeLine, an action's
 * lane: RCON where the package asks by it, else the console) as the system's own console work, so a caller allowed
 * to back the app up needs no console right; its "after" lines are sent whatever the snapshot did, so a world is never
 * left with its saving off. A stop for the instant is the caller's, through the ordinary stop and start.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SnapshotInstant {

    private SnapshotInstant() {
    }

    /** The token a backup's summary stores for an app that was not running, beside {@link SnapshotPause}'s own. */
    private static final String NOT_RUNNING = "not_running";

    /** The snapshots taken while the app is held still. */
    @FunctionalInterface
    interface Take {
        InstanceVolumes.@NonNull Held take() throws IOException;
    }

    /**
     * How one snapshot was taken.
     *
     * @param pause   how the app was held still, null when it was not running
     * @param stopped how long it stood stopped for it, null when it never stopped
     * @param copied  whether the stop held folders still for a copy, on an area that takes no instant snapshot
     */
    record Taken(@Nullable SnapshotPause pause, @Nullable Duration stopped, boolean copied) {

        /** @return how a backup of the owner as it stands now was taken, the area's say decided as it was */
        static @NonNull Taken of(@NonNull Row owner, @Nullable SnapshotPause pause, boolean cold,
                                 @Nullable Duration stopped) {
            return new Taken(pause, stopped, pause == SnapshotPause.STOPPED && !cold && !instantOn(owner));
        }

        /** @return the token its summary stores */
        private @NonNull String token() {
            return this.pause == null ? NOT_RUNNING : this.pause.token();
        }

        /**
         * @return what happened, as a backup's read and answer say it; a stop for a copy is never called one "for the
         *     snapshot" (rehearsal R18B P6)
         */
        @NonNull Microcopy words() {
            Microcopy words = HohenheimMicrocopy.INSTANCE_BACKUP.of("snapshot_taken_" + this.token()
                + (this.copied ? "_copied" : ""));
            return this.stopped == null ? words : words.withArg("took", this.stopped);
        }

        /** Records it in a backup's summary. */
        void into(@NonNull Map<String, Object> summary) {
            summary.put(InstanceBackupModel.SUMMARY_SNAPSHOT, this.token());
            if (this.stopped != null) {
                summary.put(InstanceBackupModel.SUMMARY_STOPPED_MS, this.stopped.toMillis());
            }
            if (this.copied) {
                summary.put(InstanceBackupModel.SUMMARY_COPIED, true);
            }
        }

        /** @return what a backup's summary recorded, null for a backup taken before it recorded it */
        static @Nullable Taken of(@Nullable Map<?, ?> summary) {
            Object token = summary == null ? null : summary.get(InstanceBackupModel.SUMMARY_SNAPSHOT);
            SnapshotPause pause = SnapshotPause.forToken(token);
            if (pause == null && !NOT_RUNNING.equals(token)) {
                return null;
            }
            Duration stopped = summary.get(InstanceBackupModel.SUMMARY_STOPPED_MS) instanceof Number millis
                ? Duration.ofMillis(millis.longValue()) : null;
            return new Taken(pause, stopped, Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_COPIED)));
        }
    }

    /**
     * THE decision how a running app is held still for its folders' snapshot instant, for a backup and a snapshot
     * alike.
     *
     * @param wasRunning whether the app ran when the capture began
     * @param cold       whether a lane of the same capture reads the daemon's named volumes, which is no point in time
     *                   and so needs the app stopped throughout
     * @param holds      whether the app declares folders, which the instant holds still
     * @return null when nothing is held still (it was not running, or nothing of it is snapshotted), STOPPED for a cold
     *         capture or for folders on an area that takes no instant snapshot (their hold is a copy, a point in time
     *         only while nothing writes), else its kind's say ({@link InstanceKindHandler#snapshotPause})
     */
    static @Nullable SnapshotPause pauseFor(@NonNull InstanceKindHandler handler, @NonNull Row owner,
                                            boolean wasRunning, boolean cold, boolean holds) {
        if (!wasRunning) {
            return null;
        }
        if (cold || holds && !instantOn(owner)) {
            return SnapshotPause.STOPPED;
        }
        return holds ? handler.snapshotPause(owner, GamePackages.of(owner)) : null;
    }

    /**
     * @return whether every folder of the owner lies on an area that takes an instant snapshot of a running folder;
     *         one that does not is held still by a copy while the owner stands stopped (stop-copy-start)
     */
    private static boolean instantOn(@NonNull Row owner) {
        Integer id = owner.get(InstanceModel.ID);
        return id == null || InstanceVolumes.snapshotsInstantly(id,
            HostModel.canonicalNameOf(owner.get(InstanceModel.HOST_ID)));
    }

    /**
     * Takes the snapshot as {@code pause} holds the app still: inside its game package's pause, or as it stands (a
     * stop for it is the caller's, already done; null: it was not running).
     *
     * @throws IOException when its package no longer says how to pause it, so nothing is snapshotted weaker than said
     */
    static InstanceVolumes.@NonNull Held take(@NonNull Row instance, @Nullable SnapshotPause pause,
                                              @NonNull Take snapshot) throws IOException {
        if (pause == null) {
            return snapshot.take();
        }
        return switch (pause) {
            case LIVE, WHILE_RUNNING, STOPPED -> snapshot.take();
            case PAUSED_SAVING -> {
                GamePackage declared = GamePackages.of(instance);
                GamePackage.Snapshot said = declared == null ? null : declared.snapshot();
                if (said == null) {
                    throw new IOException("its game package no longer says how to pause it for a snapshot");
                }
                yield pausingSaving(instance, said, snapshot);
            }
        };
    }

    /**
     * Refuses, before its saving is paused, a snapshot instant that would wait for the app to save into a folder at its
     * size limit: it cannot save there, so the wait could only run out (R10 Q1: "did not say within 2m").
     *
     * @throws Violations {@code snapshot_folder_full} naming the folder, what it holds and its limit; nothing changed
     */
    static void requireSavable(@NonNull Row owner, @Nullable SnapshotPause pause) {
        if (pause != SnapshotPause.PAUSED_SAVING) {
            return;
        }
        GamePackage declared = GamePackages.of(owner);
        GamePackage.Snapshot said = declared == null ? null : declared.snapshot();
        if (said == null || !said.pauses()) {
            return;
        }
        Microcopy full = fullWords(owner);
        if (full != null) {
            throw Violations.ofForm(full);
        }
    }

    /** @return the words of a folder of the app at its size limit, null when none is */
    private static @Nullable Microcopy fullWords(@NonNull Row owner) {
        Integer id = owner.get(InstanceModel.ID);
        InstanceVolumes.Full full = id == null ? null
            : InstanceVolumes.fullFolder(id, HostModel.canonicalNameOf(owner.get(InstanceModel.HOST_ID)));
        if (full == null) {
            return null;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("snapshot_folder_full")
            .withArg("name", String.valueOf((Object) owner.get(InstanceModel.NAME)))
            .withArg("volume", String.valueOf((Object) full.volume().get(InstanceVolumeModel.NAME)))
            .withArg("code", String.valueOf(RecordCodes.codeUnjudged(InstanceVolumeModel.MODEL_ID,
                String.valueOf((Object) full.volume().get(InstanceVolumeModel.ID)))))
            .withArg("used", full.used()).withArg("limit", full.limit());
    }

    /**
     * Takes the snapshot inside the app's package's pause: its "before" lines, the wait for what the server says once
     * they took effect, the snapshot, then its "after" lines whatever the snapshot did.
     *
     * @throws Violations {@code snapshot_pause_not_sent} when the wait ran out before any line was sent, and
     *                    {@code snapshot_pause_unanswered} when the server did not say it paused within the wait
     *                    (nothing is snapshotted either way, the "after" lines still go), {@code snapshot_resume_failed}
     *                    naming the lines to send by hand when they could not be sent after a snapshot was taken, which
     *                    is then let go
     */
    private static InstanceVolumes.@NonNull Held pausingSaving(@NonNull Row instance,
                                                               GamePackage.@NonNull Snapshot declared,
                                                               @NonNull Take snapshot) throws IOException {
        if (!declared.pauses()) {
            return snapshot.take();
        }
        InstanceVolumes.Held taken;
        try {
            pause(instance, declared);
            taken = snapshot.take();
        } catch (IOException | RuntimeException | Error failed) {
            try {
                resume(instance, declared);
            } catch (RuntimeException unresumed) {
                failed.addSuppressed(unresumed);
            }
            throw failed;
        }
        try {
            resume(instance, declared);
        } catch (RuntimeException unresumed) {
            taken.close();
            throw unresumed;
        }
        return taken;
    }

    private static void pause(@NonNull Row instance, GamePackage.@NonNull Snapshot declared) {
        int instanceId = instance.get(InstanceModel.ID);
        Pattern waitFor = declared.waitFor();
        List<Pattern> waits = waitFor == null ? List.of() : List.of(waitFor);
        String heard = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.INSTANCE_CONSOLE, () -> {
            try {
                return GameAsks.heard(instanceId, waits, declared.within(), () -> written(instance, declared.before()));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while pausing " + instance.get(InstanceModel.NAME)
                    + " for a snapshot", stopped);
            }
        });
        // Null: the wait ran out reaching the console, so no line went and the server was never asked to pause.
        String refusal = heard == null ? "snapshot_pause_not_sent"
            : waitFor != null && !GamePatterns.finds(waitFor, heard) ? "snapshot_pause_unanswered" : null;
        // A folder that filled up meanwhile is why it never said it saved: said as that, never as its silence.
        Microcopy full = "snapshot_pause_unanswered".equals(refusal) ? fullWords(instance) : null;
        if (full != null) {
            throw Violations.ofForm(full);
        }
        if (refusal != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(refusal)
                .withArg("name", instance.get(InstanceModel.NAME))
                .withArg("lines", String.join(", ", declared.before()))
                .withArg("within", declared.within()));
        }
    }

    private static void resume(@NonNull Row instance, GamePackage.@NonNull Snapshot declared) {
        try {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.INSTANCE_CONSOLE,
                () -> written(instance, declared.after()));
        } catch (RuntimeException unresumed) {
            Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("snapshot_resume_failed")
                .withArg("name", instance.get(InstanceModel.NAME))
                .withArg("lines", String.join(", ", declared.after()))
                .withArg("reason", HohenheimViolations.reasonOf(unresumed)));
            refused.initCause(unresumed);
            throw refused;
        }
    }

    /** @return what the server answered the lines, each through the console's writer, in order */
    private static @NonNull String written(@NonNull Row instance, @NonNull List<String> lines) {
        StringBuilder replies = new StringBuilder();
        for (String line : lines) {
            InstanceOperations.LineSent sent = InstanceOperationHandlers.writeLine(instance, line);
            if (sent.reply() != null) {
                replies.append(sent.reply()).append('\n');
            }
        }
        return replies.toString();
    }
}
