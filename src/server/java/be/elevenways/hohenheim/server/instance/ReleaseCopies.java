package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The copy a release takes of an app's kept folders just before it changes the app: kept for {@link #KEPT_FOR} as
 * one of the app's snapshots, read-only on its server, then deleted by {@link #sweep}.
 *
 * AIDEV-NOTE: put back as any snapshot of an application is ({@link InstanceSnapshots#restore}, its kept folders
 * alone: ApplicationFolderRestore). The room each holds apart from its folders is counted by the daily sweep from its
 * server's quota groups ({@link #countRoom}), so an app's read says it as of that count.
 *
 * AIDEV-NOTE: THE DANGER here is deleting what is not such a copy. A copy is deleted only once it is established to be
 * one: from its record ({@link InstanceSnapshotModel#BEFORE_RELEASE}, written by the release that took it), or, for a
 * copy taken before that record existed, from its name AND its place together: it lies where its kind puts the copies
 * of one of the app's kept folders ({@link VolumeOperations#copies}), it is what that kind's snapshot makes, its name
 * is that folder's followed by {@link #LABEL} and the instant it was taken, and no snapshot row names it. Its age is read
 * off that instant, never off the file system. Anything else found there stays and is counted; a place that cannot be
 * read and a server that does not answer lose nothing; an app that is gone or in the trash is left to the rule its
 * data has (its purge deletes its snapshots), never this one.
 *
 * AIDEV-NOTE: a restore's rollback copy ({@link InstanceVolumes.RollbackPoint#LABEL}) left by a process killed before
 * its journal named it (LE8: before the journal was written first) is judged the same way, by name and place and age;
 * an app whose restore is still recorded is not swept at all, since its journal may name a copy its next boot puts
 * back from, and counts as busy.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ReleaseCopies {

    /** How long a release's copy is kept as a way back (Jelle, 2026-12-17: "old safety copies can be deleted"). */
    public static final Duration KEPT_FOR = Duration.ofDays(7);

    /** The label a release takes its copies under: the first word of each copy's name after its folder's. */
    public static final String LABEL = "predeploy";

    /**
     * A copy's name after its folder's, as {@code ShellVolumeOperations.snapshotPathFor} and
     * {@code ZfsVolumeOperations} write it ({@link VolumeOperations#stamp}): a release's {@link #LABEL} or a restore's
     * rollback label, then the instant with its colons and its dot made dashes; the fraction is absent at a whole
     * second. Either case: a copy at a place its label fixes ({@link VolumeOperations#holdPath}) is lower case.
     */
    private static final Pattern STAMPED = Pattern.compile("(?:" + Pattern.quote(LABEL) + "|"
        + Pattern.quote(InstanceVolumes.RollbackPoint.LABEL)
        + ")-(\\d{4}-\\d{2}-\\d{2})T(\\d{2})-(\\d{2})-(\\d{2})(?:-(\\d{1,9}))?Z", Pattern.CASE_INSENSITIVE);

    private ReleaseCopies() {
    }

    /**
     * When a copy whose name after its folder's is {@code suffix} was taken, read off its name.
     *
     * @return null for a name that is not a release's copy's
     */
    static @Nullable Instant takenAt(@NonNull String suffix) {
        Matcher matcher = STAMPED.matcher(suffix);
        if (!matcher.matches()) {
            return null;
        }
        String fraction = matcher.group(5);
        try {
            return Instant.parse(matcher.group(1) + "T" + matcher.group(2) + ":" + matcher.group(3) + ":"
                + matcher.group(4) + (fraction == null ? "" : "." + fraction) + "Z");
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }

    /**
     * Records the copies a release just took as one snapshot of the app; a failure to record is said in the release's
     * own log and leaves the copies to the rule for copies without a record, never failing the release.
     *
     * @return the snapshot's id, null when none was taken or it could not be recorded
     */
    public static @Nullable Integer record(int applicationId, @NonNull String serverName, int operationId,
                                           @NonNull List<InstanceVolumes.Held.Kept> kept) {
        if (kept.isEmpty()) {
            return null;
        }
        try {
            return InstanceSnapshots.recordBeforeRelease(applicationId, serverName, operationId, kept);
        } catch (RuntimeException unrecorded) {
            Blast.log("RELEASE COPIES: could not record the copies of application", applicationId, "-",
                HohenheimViolations.reasonOf(unrecorded));
            return null;
        }
    }

    /**
     * What one sweep did and left, each a count of copies (a recorded copy counts once, whatever its folders).
     *
     * @param deleted        copies deleted: recorded ones, and ones without a record established by name and place
     * @param young          copies without a record taken within {@link #KEPT_FOR}: they stay until then
     * @param notUnderstood  entries where an app's copies lie that are no release's copy Hohenheim made: they stay
     * @param unread         folders whose copies could not be read, and apps whose server is not known: nothing lost
     * @param refused        copies the server did not delete: they stay for the next sweep
     * @param busy           apps another operation held: swept the next time
     */
    public record Swept(int deleted, int young, int notUnderstood, int unread, int refused, int busy) {
    }

    /**
     * Deletes every release copy of a live app taken more than {@link #KEPT_FOR} ago, each under its app's operation
     * claim, and counts what it leaves (see the class note for what decides it): every app that keeps a folder or holds
     * a recorded copy.
     */
    public static @NonNull Swept sweep() {
        Set<Integer> owners = new TreeSet<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find().all()) {
            if (InstanceVolumes.kept(volume) && volume.get(InstanceVolumeModel.INSTANCE_ID) instanceof Integer id) {
                owners.add(id);
            }
        }
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true)).all()) {
            if (snapshot.get(InstanceSnapshotModel.INSTANCE_ID) instanceof Integer id) {
                owners.add(id);
            }
        }
        return sweep(owners);
    }

    /** {@link #sweep()} of the named apps alone. */
    public static @NonNull Swept sweep(@NonNull Collection<Integer> owners) {
        Instant cutoff = Now.instant().minus(KEPT_FOR);
        int[] tally = new int[6];
        if (owners.isEmpty()) {
            return swept(tally);
        }
        // A soft-deleted app is not found here: it keeps its copies until its purge deletes its snapshots.
        Map<Integer, Row> live = new HashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(owners))).all()) {
            live.put(app.get(InstanceModel.ID), app);
        }
        InstanceService instances = new InstanceService();
        InstanceSnapshots snapshots = new InstanceSnapshots(instances);
        for (Integer owner : owners) {
            Row app = live.get(owner);
            if (app == null) {
                continue;
            }
            try {
                instances.operations().exclusive(owner, InstanceOperationLock.Contention.REFUSE,
                    () -> sweepOne(snapshots, app, cutoff, tally));
            } catch (Violations held) {
                tally[5]++;
            } catch (RuntimeException unswept) {
                // One app's failure is never the end of the others' sweep; nothing of it was deleted past what it said.
                tally[3]++;
                Blast.log("RELEASE COPIES: the copies of application", owner, "were not swept -",
                    HohenheimViolations.reasonOf(unswept));
            }
        }
        Swept swept = swept(tally);
        if (swept.deleted() + swept.notUnderstood() + swept.unread() + swept.refused() + swept.busy() > 0) {
            Blast.log("RELEASE COPIES: deleted", swept.deleted(), "- kept: younger", swept.young(), "not understood",
                swept.notUnderstood(), "not read", swept.unread(), "not deleted by their server", swept.refused(),
                "apps busy", swept.busy());
        }
        return swept;
    }

    private static @NonNull Swept swept(int @NonNull [] tally) {
        return new Swept(tally[0], tally[1], tally[2], tally[3], tally[4], tally[5]);
    }

    /**
     * One live app's sweep, under its claim: its recorded copies first, then the copies no row names; an app whose
     * restore is recorded is counted busy and left whole.
     */
    private static void sweepOne(@NonNull InstanceSnapshots snapshots, @NonNull Row app, @NonNull Instant cutoff,
                                 int @NonNull [] tally) {
        int owner = app.get(InstanceModel.ID);
        // Read again under the claim: a restore recorded since the list was read holds copies its journal names.
        Row now = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(owner)).first();
        if (now == null || now.get(InstanceModel.RESTORE_SETTLED) != null) {
            tally[5]++;
            return;
        }
        InstanceSnapshots.Pruned pruned = snapshots.pruneReleaseCopies(owner, cutoff);
        tally[0] += pruned.deleted();
        tally[4] += pruned.refused();
        countRoom(owner);
        String serverName = HostModel.nameOf(app.get(InstanceModel.HOST_ID));
        List<InstanceVolumes.FolderCopies> folders;
        try {
            folders = InstanceVolumes.copiesOf(owner, serverName);
        } catch (RuntimeException unknownServer) {
            tally[3]++;
            return;
        }
        Set<String> recorded = InstanceSnapshots.keptPathsOf(owner);
        for (InstanceVolumes.FolderCopies folder : folders) {
            List<VolumeOperations.FoundCopy> copies = folder.copies();
            if (copies == null) {
                tally[3]++;
                continue;
            }
            List<String> old = new ArrayList<>();
            for (VolumeOperations.FoundCopy copy : copies) {
                if (recorded.contains(copy.path())) {
                    continue;
                }
                Instant taken = copy.made() ? takenAt(copy.suffix()) : null;
                if (taken == null) {
                    tally[2]++;
                } else if (taken.isAfter(cutoff)) {
                    tally[1]++;
                } else {
                    old.add(copy.path());
                }
            }
            for (String path : old) {
                try {
                    InstanceVolumes.deleteSnapshots(serverName, List.of(path));
                    tally[0]++;
                    Blast.log("RELEASE COPIES: deleted", path, "of folder",
                        folder.volume().get(InstanceVolumeModel.NAME), "of application", owner, "on", serverName);
                } catch (RuntimeException kept) {
                    tally[4]++;
                    Blast.log("RELEASE COPIES: could not delete", path, "-", HohenheimViolations.reasonOf(kept));
                }
            }
        }
    }

    /**
     * Counts onto each recorded copy of an app what it holds apart from its folders now: the sum of its folder copies'
     * exclusive bytes as their server's quota groups count them, none where one of them is not known.
     */
    private static void countRoom(int owner) {
        for (Row copy : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(owner))
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true)).all()) {
            long room = 0;
            boolean known = true;
            for (Map<String, Object> entry : InstanceSnapshots.inventoryOf(copy).values()) {
                if (entry.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String path
                        && entry.get(InstanceSnapshots.HOST_SERVER) instanceof String server) {
                    VolumeOperations.CopyRoom counted = InstanceVolumes.copyRoom(server, path);
                    if (counted == null) {
                        known = false;
                        break;
                    }
                    room += counted.exclusive();
                }
            }
            Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.ID.eq(copy.get(InstanceSnapshotModel.ID)))
                .assign(InstanceSnapshotModel.TOTAL_BYTES, known ? (Object) room : null).updateAll();
        }
    }

    /**
     * Per app that holds recorded release copies, the line its read says of them: how many, the oldest and the newest,
     * how long each is kept, that a restore of one puts the app's kept folders back, and the room they held at the last
     * daily count where it is known.
     *
     * @return per key of such an app, its line in the reader's words; one read whatever the number of apps
     */
    public static @NonNull Map<String, RecordReadLines.Line> readLines(@NonNull List<Row> apps,
                                                                      @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new HashMap<>();
        if (apps.isEmpty()) {
            return lines;
        }
        Map<Integer, List<Row>> byApp = new HashMap<>();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.in(apps.stream()
                    .map(app -> (Integer) app.get(InstanceModel.ID)).toList()))
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
                .where(InstanceSnapshotModel.STATUS.eq(InstanceSnapshotModel.STATUS_COMPLETE)).all()) {
            byApp.computeIfAbsent(snapshot.get(InstanceSnapshotModel.INSTANCE_ID), nothing -> new ArrayList<>())
                .add(snapshot);
        }
        byApp.forEach((app, copies) -> {
            Instant oldest = null;
            Instant newest = null;
            long room = 0;
            boolean roomKnown = true;
            for (Row copy : copies) {
                Instant at = copy.get(InstanceSnapshotModel.CREATED_AT);
                if (at != null) {
                    oldest = oldest == null || at.isBefore(oldest) ? at : oldest;
                    newest = newest == null || at.isAfter(newest) ? at : newest;
                }
                Long bytes = copy.get(InstanceSnapshotModel.TOTAL_BYTES);
                if (bytes == null) {
                    roomKnown = false;
                } else {
                    room += bytes;
                }
            }
            if (oldest == null) {
                return;
            }
            Microcopy roomWords = roomKnown
                ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_room").withArg("room",
                    ByteUnit.BYTE.bytes(room))
                : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_room_unknown");
            lines.put(String.valueOf(app), new RecordReadLines.Line("copies before releases", access.text(
                HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_read").withArg("count", copies.size())
                    .withArg("oldest", oldest).withArg("newest", newest).withArg("days", KEPT_FOR.toDays())
                    .withArg("room", roomWords))));
        });
        return lines;
    }
}
