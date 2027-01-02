package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.server.host.DiskFill;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The copy a release takes of an app's kept folders just before it changes the app: kept for {@link #keptFor} as
 * one of the app's snapshots, read-only on its server, then deleted by {@link #sweep}, or sooner where they hold much
 * and a backup holds what they do ({@link EarlyCopies}, in that sweep and after a backup: {@link #afterBackup}).
 *
 * AIDEV-NOTE: put back as any snapshot of an application is ({@link InstanceSnapshots#restore}, its kept folders
 * alone: ApplicationFolderRestore). The room they hold apart from its folders is counted by the daily sweep
 * ({@link CopiesRoom#count}), so an app's read says it as of that count.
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
 * AIDEV-NOTE: beside the age, a count ({@link #keptNewest}, {@link #keepNewest}): of the copies so established, those
 * older than the app's newest releases' are deleted too, in the daily sweep and after a release that succeeded took its
 * own ({@link #afterRelease}). A restore's rollback copy is never counted: it is no release's.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ReleaseCopies {

    /** @return how long a release's copy is kept at most ({@link HohenheimSettings.Releases#COPIES_DAYS}) */
    public static @NonNull Duration keptFor() {
        return Duration.ofDays(HohenheimSettings.positiveOrDefault(HohenheimSettings.Releases.COPIES_DAYS));
    }

    /**
     * @return how many of an app's release copies are kept at most, the newest, whatever their age
     *         ({@link HohenheimSettings.Releases#COPIES_KEPT}); one release's copies of all its folders count as one
     */
    public static int keptNewest() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Releases.COPIES_KEPT);
    }

    /**
     * The longest pause between two folders' copies one release takes: it takes them one after another
     * ({@link InstanceVolumes#snapshotAll}, instant snapshots alone), each stamped with its own instant just before its
     * snapshot ({@link VolumeOperations#stamp}), so they lie milliseconds apart. Two copies of one folder are never one
     * release's.
     */
    static final Duration ONE_RELEASE = Duration.ofMinutes(1);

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
            Blast.log("RELEASE COPIES: could not record the copies of", named(applicationId), "-",
                HohenheimViolations.reasonOf(unrecorded));
            return null;
        }
    }

    /**
     * What one sweep did and left, each a count of copies (a recorded copy counts once, whatever its folders).
     *
     * @param deleted        copies deleted: recorded ones, and ones without a record established by name and place
     * @param young          copies without a record kept: taken within {@link #keptFor} and among the
     *                       {@link #keptNewest} newest releases' copies; they stay until one of both no longer holds
     * @param notUnderstood  entries where an app's copies lie that are no release's copy Hohenheim made: they stay
     * @param unread         folders whose copies could not be read, and apps whose copies could not be listed (their
     *                       server is not known, or its listing failed): nothing lost, each said by name
     * @param refused        copies the server did not delete: they stay for the next sweep
     * @param busy           apps still held by another operation after the sweep waited {@link
     *                       InstanceOperationLock#QUEUE_SECONDS} for them, or whose restore is recorded: swept the next
     *                       time; an app the sweep waited for and then swept is not busy
     */
    public record Swept(int deleted, int young, int notUnderstood, int unread, int refused, int busy) {
    }

    /**
     * Deletes every release copy of a live app taken more than {@link #keptFor} ago or older than its
     * {@link #keptNewest} newest releases' copies, each under its app's operation claim, and counts what it leaves
     * (see the class note for what decides it): every app that keeps a folder or holds a recorded copy.
     */
    public static @NonNull Swept sweep() {
        Set<Integer> owners = new TreeSet<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find().all()) {
            if (InstanceVolumes.heldByCopies(volume) && volume.get(InstanceVolumeModel.INSTANCE_ID) instanceof Integer id) {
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
        return sweep(owners, Now.instant().minus(keptFor()));
    }

    /**
     * Deletes the copies of one app older than its {@link #keptNewest} newest releases' copies, whatever their age:
     * what a release that succeeded runs once it took its own copy, on its own thread under the app's claim, which
     * this holds again.
     *
     * AIDEV-NOTE: never before the release took its copy (the count would keep one old copy too many), never for a
     * release that failed (its copy may be the one a person goes back to), and the age rule stays the daily sweep's.
     * A copy a running restore uses is never taken: an app whose restore is recorded is left whole.
     */
    public static @NonNull Swept afterRelease(int owner) {
        return sweep(List.of(owner), null);
    }

    /**
     * Lets an app's copies go that a backup which just completed holds ({@link EarlyCopies}); nothing for an app
     * another operation holds, which the daily sweep takes. Never throws: the backup it follows is made.
     */
    public static void afterBackup(int owner) {
        try {
            Row app = CopiesRoom.of(owner).isEmpty() ? null
                : Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(owner)).first();
            if (app == null) {
                return;
            }
            InstanceService instances = new InstanceService();
            instances.operations().exclusive(owner, InstanceOperationLock.Contention.REFUSE, () -> {
                if (!restoreRecorded(owner)) {
                    EarlyCopies.go(new InstanceSnapshots(instances), owner, false);
                }
            });
        } catch (RuntimeException left) {
            Blast.log("RELEASE COPIES: the copies of app", owner, "are left to the daily cleaning after its backup -",
                HohenheimViolations.reasonOf(left));
        }
    }

    /** @return whether the app is gone or a restore of it is recorded, whose journal may name one of its copies */
    static boolean restoreRecorded(int owner) {
        Row now = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(owner)).first();
        return now == null || now.get(InstanceModel.RESTORE_SETTLED) != null;
    }

    /**
     * @param cutoff copies taken at or before it go whatever the count; null for the count alone
     *
     * AIDEV-NOTE: an app another operation holds is not skipped for the day: once every other app is swept, the
     * sweep waits for it as a queued operation does ({@link InstanceOperationLock.Contention#QUEUE}) and sweeps it
     * then. Only a claim refusal counts it busy; any other refusal of its sweep is a sweep that failed, said by name.
     */
    private static @NonNull Swept sweep(@NonNull Collection<Integer> owners, @Nullable Instant cutoff) {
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
        List<Row> held = new ArrayList<>();
        for (Integer owner : owners) {
            Row app = live.get(owner);
            if (app != null && !sweepUnder(instances, InstanceOperationLock.Contention.REFUSE, snapshots, app, cutoff,
                    tally)) {
                held.add(app);
            }
        }
        for (Row app : held) {
            Blast.log("RELEASE COPIES:", named(app), "is held by another operation; once the other apps are swept,"
                + " the sweep waits up to", InstanceOperationLock.QUEUE_SECONDS, "seconds for it to let go");
            if (!sweepUnder(instances, InstanceOperationLock.Contention.QUEUE, snapshots, app, cutoff, tally)) {
                tally[5]++;
                Blast.log("RELEASE COPIES:", named(app), "was still held after",
                    InstanceOperationLock.QUEUE_SECONDS, "seconds; its copies are swept at the next daily cleaning");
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
     * @return the app as every line of this sweep names it: its code, then its name; a code that cannot be read now
     *         leaves its id, as a line said from a catch must never throw
     */
    private static @NonNull String named(@NonNull Row app) {
        return named(app.get(InstanceModel.ID), app.get(InstanceModel.NAME));
    }

    /** {@link #named(Row)} of an app known by its id alone, in the trash too. */
    private static @NonNull String named(int id) {
        Row app;
        try {
            app = Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(id)).first();
        } catch (RuntimeException unread) {
            app = null;
        }
        return app == null ? named(id, null) : named(app);
    }

    private static @NonNull String named(int id, @Nullable Object name) {
        String code;
        try {
            code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
        } catch (RuntimeException unread) {
            code = null;
        }
        return (code == null ? "application " + id : code) + (name == null ? "" : " " + name);
    }

    /**
     * Sweeps one app under its claim, taken as {@code contention} says; a sweep that fails is counted unread and said.
     *
     * @return false when another operation held the app and nothing of it was swept
     */
    private static boolean sweepUnder(@NonNull InstanceService instances,
                                      InstanceOperationLock.@NonNull Contention contention,
                                      @NonNull InstanceSnapshots snapshots, @NonNull Row app, @Nullable Instant cutoff,
                                      int @NonNull [] tally) {
        int owner = app.get(InstanceModel.ID);
        try {
            instances.operations().exclusive(owner, contention, () -> {
                if (contention == InstanceOperationLock.Contention.QUEUE) {
                    Blast.log("RELEASE COPIES:", named(app), "was let go; sweeping its copies now");
                }
                sweepOne(snapshots, app, cutoff, tally);
            });
            return true;
        } catch (RuntimeException unswept) {
            if (unswept instanceof Violations refused && InstanceOperationLock.refusedAsBusy(refused)) {
                return false;
            }
            // One app's failure is never the end of the others' sweep; nothing of it was deleted past what it said.
            tally[3]++;
            Blast.log("RELEASE COPIES: the copies of", named(app), "were not swept -",
                HohenheimViolations.reasonOf(unswept));
            return true;
        }
    }

    /** A copy without a record that the age rule leaves: its folder, its path and when it was taken. */
    private record Unrecorded(@NonNull String folder, @NonNull String path, @NonNull Instant taken) {
    }

    /**
     * One release's copies as the count sees them: a recorded copy by its row, or the copies without a record taken
     * together.
     *
     * @param at     when it was taken: the row's, or the newest of the copies' stamps
     * @param row    the recorded copy's id, null for copies without a record
     * @param copies the copies without a record, none for a recorded copy
     */
    private record Release(@NonNull Instant at, @Nullable Integer row, @NonNull List<Unrecorded> copies) {
    }

    /**
     * One live app's sweep, under its claim: its recorded copies first, then the copies no row names, then the count;
     * an app whose restore is recorded is counted busy and left whole.
     */
    private static void sweepOne(@NonNull InstanceSnapshots snapshots, @NonNull Row app, @Nullable Instant cutoff,
                                 int @NonNull [] tally) {
        int owner = app.get(InstanceModel.ID);
        // Read again under the claim: a restore recorded since the list was read holds copies its journal names.
        Row now = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(owner)).first();
        if (now == null || now.get(InstanceModel.RESTORE_SETTLED) != null) {
            tally[5]++;
            Blast.log("RELEASE COPIES:", named(app), now == null ? "is gone" : "has a restore recorded",
                "- its copies are left whole until it ends");
            return;
        }
        if (cutoff != null) {
            InstanceSnapshots.Pruned pruned = snapshots.pruneReleaseCopies(owner, cutoff);
            tally[0] += pruned.deleted();
            tally[4] += pruned.refused();
            CopiesRoom.count(owner);
            InstanceSnapshots.Pruned early = EarlyCopies.go(snapshots, owner, true);
            tally[0] += early.deleted();
            tally[4] += early.refused();
        }
        String serverName = HostModel.nameOf(app.get(InstanceModel.HOST_ID));
        List<InstanceVolumes.FolderCopies> folders;
        try {
            folders = InstanceVolumes.copiesOf(owner, serverName);
        } catch (RuntimeException unknownServer) {
            tally[3]++;
            Blast.log("RELEASE COPIES: the copies of", named(app), "on", serverName, "could not be listed -",
                HohenheimViolations.reasonOf(unknownServer));
            return;
        }
        Set<String> recorded = InstanceSnapshots.keptPathsOf(owner);
        List<Unrecorded> standing = new ArrayList<>();
        for (InstanceVolumes.FolderCopies folder : folders) {
            List<VolumeOperations.FoundCopy> copies = folder.copies();
            if (copies == null) {
                tally[3]++;
                Blast.log("RELEASE COPIES: none of the copies of folder", folder.volume().get(InstanceVolumeModel.NAME),
                    "of", named(app), "on", serverName, "is deleted, as they were not read -", folder.unread());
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
                } else if (cutoff == null || taken.isAfter(cutoff)) {
                    if (byRelease(copy.suffix())) {
                        standing.add(new Unrecorded(String.valueOf((Object) folder.volume().get(
                            InstanceVolumeModel.NAME)), copy.path(), taken));
                    } else {
                        tally[1]++;
                    }
                } else {
                    old.add(copy.path());
                }
            }
            for (String path : old) {
                try {
                    InstanceVolumes.deleteSnapshots(serverName, List.of(path));
                    tally[0]++;
                    Blast.log("RELEASE COPIES: deleted", path, "of folder",
                        folder.volume().get(InstanceVolumeModel.NAME), "of", named(app), "on", serverName);
                } catch (RuntimeException kept) {
                    tally[4]++;
                    Blast.log("RELEASE COPIES: could not delete", path, "-", HohenheimViolations.reasonOf(kept));
                }
            }
        }
        keepNewest(snapshots, owner, app, serverName, cutoff, standing, tally);
    }

    /** @return whether a stamped copy's name after its folder's is a release's ({@link #LABEL}), not a restore's */
    private static boolean byRelease(@NonNull String suffix) {
        return suffix.regionMatches(true, 0, LABEL + "-", 0, LABEL.length() + 1);
    }

    /**
     * Deletes an app's release copies older than its {@link #keptNewest} newest releases' copies, counted over its
     * recorded copies and its copies without a record together, by the instant each was taken.
     *
     * AIDEV-NOTE: copies without a record are told apart into releases by their stamps alone ({@link #ONE_RELEASE}):
     * two releases joined as one only keep more. A release taken at the same instant as the oldest one kept is kept
     * too, as the two cannot be told apart by age.
     *
     * @param app      the app, named in each line said
     * @param standing the copies without a record under a release's label that the age rule left
     */
    private static void keepNewest(@NonNull InstanceSnapshots snapshots, int owner, @NonNull Row app,
                                   @NonNull String serverName,
                                   @Nullable Instant cutoff, @NonNull List<Unrecorded> standing,
                                   int @NonNull [] tally) {
        List<Release> releases = new ArrayList<>();
        for (Row copy : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(owner))
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true)).all()) {
            Instant at = copy.get(InstanceSnapshotModel.CREATED_AT);
            // A row the age rule took and its server kept is that rule's; one with no instant is never counted out.
            if (at != null && (cutoff == null || at.isAfter(cutoff))) {
                releases.add(new Release(at, copy.get(InstanceSnapshotModel.ID), List.of()));
            }
        }
        releases.addAll(grouped(standing));
        releases.sort(Comparator.comparing(Release::at).reversed());
        List<Release> going = new ArrayList<>();
        int most = keptNewest();
        if (releases.size() > most) {
            Instant oldestKept = releases.get(most - 1).at();
            for (Release release : releases.subList(most, releases.size())) {
                if (release.at().isBefore(oldestKept)) {
                    going.add(release);
                }
            }
        }
        List<Integer> rows = new ArrayList<>();
        int kept = standing.size();
        for (Release release : going) {
            if (release.row() != null) {
                rows.add(release.row());
            }
            kept -= release.copies().size();
        }
        tally[1] += kept;
        InstanceSnapshots.Pruned pruned = snapshots.pruneReleaseCopies(owner, rows);
        tally[0] += pruned.deleted();
        tally[4] += pruned.refused();
        for (Release release : going) {
            for (Unrecorded copy : release.copies()) {
                try {
                    InstanceVolumes.deleteSnapshots(serverName, List.of(copy.path()));
                    tally[0]++;
                    Blast.log("RELEASE COPIES: deleted", copy.path(), "of folder", copy.folder(), "of", named(app),
                        "on", serverName, "- older than its", most, "newest");
                } catch (RuntimeException refused) {
                    tally[4]++;
                    Blast.log("RELEASE COPIES: could not delete", copy.path(), "-",
                        HohenheimViolations.reasonOf(refused));
                }
            }
        }
    }

    /**
     * @return the copies without a record as the releases that took them, oldest first: a copy joins the one before
     *         it unless that release holds a copy of its folder already or was taken over {@link #ONE_RELEASE} before
     */
    private static @NonNull List<Release> grouped(@NonNull List<Unrecorded> standing) {
        List<Unrecorded> ordered = new ArrayList<>(standing);
        ordered.sort(Comparator.comparing(Unrecorded::taken));
        List<Release> releases = new ArrayList<>();
        List<Unrecorded> current = new ArrayList<>();
        for (Unrecorded copy : ordered) {
            boolean apart = !current.isEmpty() && (current.stream().anyMatch(one -> one.folder().equals(copy.folder()))
                || Duration.between(current.getLast().taken(), copy.taken()).compareTo(ONE_RELEASE) > 0);
            if (apart) {
                releases.add(new Release(current.getLast().taken(), null, List.copyOf(current)));
                current = new ArrayList<>();
            }
            current.add(copy);
        }
        if (!current.isEmpty()) {
            releases.add(new Release(current.getLast().taken(), null, List.copyOf(current)));
        }
        return releases;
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
            List<Row> dated = new ArrayList<>(copies.stream()
                .filter(copy -> copy.get(InstanceSnapshotModel.CREATED_AT) != null).toList());
            if (dated.isEmpty()) {
                return;
            }
            dated.sort(Comparator.comparing(CopiesRoom::takenAt).reversed());
            List<Microcopy> read = new ArrayList<>();
            read.add(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_read").withArg("count", copies.size())
                .withArg("oldest", CopiesRoom.takenAt(dated.getLast()))
                .withArg("newest", CopiesRoom.takenAt(dated.getFirst())).withArg("days", keptFor().toDays())
                .withArg("kept", keptNewest()));
            read.add(CopiesRoom.words(dated));
            read.add(soonerWords());
            // More than the count keeps lie there only until the next cleaning: say so, as a release that failed
            // deletes none (afterRelease).
            if (copies.size() > keptNewest()) {
                read.add(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_over").withArg("kept", keptNewest()));
            }
            lines.put(String.valueOf(app), new RecordReadLines.Line("copies before releases",
                access.text(Microcopy.sentences(read))));
        });
        return lines;
    }

    /** @return when an app's copies go before their days are over, and that the newest never does */
    static @NonNull Microcopy soonerWords() {
        int share = Objects.requireNonNullElse(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.COPIES_ROOM_PERCENT), 0);
        return HohenheimMicrocopy.INSTANCE_SNAPSHOT.of(share > 0 ? "release_copies_sooner"
            : "release_copies_sooner_full").withArg("share", Percent.of(share))
            .withArg("full", Percent.of(DiskFill.HIGH.fromPercent()));
    }

    /**
     * What a roll back says of each app's data when no copy of its folders from before the release it leaves is kept
     * any more: that they stay as they are, and the backup nearest before that release.
     *
     * @param retired per app the kept release that serves again
     * @return an app is left out while its copy is there, while it keeps no folder a release copies, and where no
     *         release is known to have replaced that one; read in one go however many apps
     */
    public static @NonNull Map<Integer, Microcopy> goneWords(@NonNull Map<Integer, Integer> retired) {
        Map<Integer, Microcopy> words = new HashMap<>();
        if (retired.isEmpty()) {
            return words;
        }
        Map<Integer, Row> left = new HashMap<>();
        for (Row operation : Models.get(ReleaseOperationModel.class).find().only(ReleaseOperationModel.FOR_ID,
                    ReleaseOperationModel.RETIRED_INSTANCE_ID, ReleaseOperationModel.STARTED_AT)
                .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(ReleaseOperationModel.RETIRED_INSTANCE_ID.in(List.copyOf(retired.values())))
                .where(ReleaseOperationModel.STATUS.in(ReleaseOperationModel.TRAFFIC_TAKEN_STATUSES))
                .orderBy(ReleaseOperationModel.ID, SortOrder.DESC).all()) {
            Integer app = operation.get(ReleaseOperationModel.FOR_ID);
            if (operation.get(ReleaseOperationModel.RETIRED_INSTANCE_ID).equals(retired.get(app))) {
                left.putIfAbsent(app, operation);
            }
        }
        left.values().removeIf(operation -> operation.get(ReleaseOperationModel.STARTED_AT) == null);
        left.keySet().retainAll(InstanceVolumes.keepingAny(left.keySet()));
        if (left.isEmpty()) {
            return words;
        }
        Set<Integer> kept = new HashSet<>();
        for (Row copy : Models.get(InstanceSnapshotModel.class).find().only(InstanceSnapshotModel.RELEASE_OPERATION_ID)
                .where(InstanceSnapshotModel.STATUS.eq(InstanceSnapshotModel.STATUS_COMPLETE))
                .where(InstanceSnapshotModel.RELEASE_OPERATION_ID.in(left.values().stream()
                    .map(operation -> (Integer) operation.get(ReleaseOperationModel.ID)).toList())).all()) {
            kept.add(copy.get(InstanceSnapshotModel.RELEASE_OPERATION_ID));
        }
        left.values().removeIf(operation -> kept.contains((Integer) operation.get(ReleaseOperationModel.ID)));
        if (left.isEmpty()) {
            return words;
        }
        Map<Integer, Row> before = new HashMap<>();
        Map<Integer, Row> after = new HashMap<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find().only(InstanceBackupModel.INSTANCE_ID,
                    InstanceBackupModel.STATUS, InstanceBackupModel.REMOTE_KEY, InstanceBackupModel.STARTED_AT,
                    InstanceBackupModel.CREATED_AT)
                .where(InstanceBackupModel.INSTANCE_ID.in(List.copyOf(left.keySet())))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE))
                .orderBy(InstanceBackupModel.CREATED_AT, SortOrder.DESC)
                .orderBy(InstanceBackupModel.ID, SortOrder.DESC).all()) {
            Integer app = backup.get(InstanceBackupModel.INSTANCE_ID);
            Instant made = InstanceBackupModel.madeAt(backup);
            if (made == null || !InstanceBackupModel.isRestorable(backup)) {
                continue;
            }
            if (made.isBefore(left.get(app).get(ReleaseOperationModel.STARTED_AT))) {
                before.putIfAbsent(app, backup);
            } else {
                after.put(app, backup);
            }
        }
        left.forEach((app, operation) -> {
            Row nearest = before.getOrDefault(app, after.get(app));
            Microcopy said = HohenheimMicrocopy.INSTANCE_SNAPSHOT.of(before.containsKey(app)
                    ? "release_copy_gone_before" : nearest != null ? "release_copy_gone_after" : "release_copy_gone")
                .withArg("release", operation.get(ReleaseOperationModel.STARTED_AT));
            words.put(app, nearest == null ? said : said.withArg("backup", RecordCodes.nameUnjudged(
                InstanceBackupModel.MODEL_ID, String.valueOf((Object) nearest.get(InstanceBackupModel.ID))))
                .withArg("at", Objects.requireNonNull(InstanceBackupModel.madeAt(nearest))));
        });
        return words;
    }
}
