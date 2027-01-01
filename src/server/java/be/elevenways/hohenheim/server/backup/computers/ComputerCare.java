package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupConnectionModel.Outcome;
import be.elevenways.hohenheim.model.BackupPlaceCopyModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceKeeper;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.SshKeyModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CapabilityHolders;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.security.RecordCapabilities;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What Hohenheim does for the places computers back up into without being asked: an instant copy and then the room of
 * what was removed, right after a backup; the check of the stored blocks; and what the people of a place are told.
 *
 * AIDEV-NOTE: a computer can only add and mark as removed (borg serve --append-only), so what a thief removes is still
 * in the copy taken before Hohenheim freed it, for {@link #COPIES_FOR}. Where a storage makes no copies nothing is
 * freed but by a person's word ({@link #makeRoom}).
 *
 * AIDEV-NOTE: everything that reads a drive follows a backup, when that drive is awake anyway: a computer that stays
 * away keeps its copies longer, and its drive is not woken for them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerCare {

    /** How long a place can be put back to a copy. */
    public static final Duration COPIES_FOR = Duration.ofDays(14);

    /** How long a computer has to go on after a backup, to thin its old ones, before its place is cared for. */
    private static final Duration SETTLES = Duration.ofSeconds(60);

    private static final Duration CHECK_EVERY = Duration.ofDays(7);
    private static final Duration SLICE = Duration.ofMinutes(10);
    /** How long a check waits for others at the drive at most: one that is always read would never be checked. */
    private static final Duration GIVES_WAY_FOR = Duration.ofDays(2);
    private static final Duration LEAST_SLICE = Duration.ofMinutes(1);

    /** Between these the check reads nothing: other work of the night has the drives. */
    private static final LocalTime QUIET_FROM = LocalTime.of(3, 0);
    private static final LocalTime QUIET_UNTIL = LocalTime.of(5, 30);

    /** More people than this are not told one by one: every administrator is instead. */
    private static final int MOST_PEOPLE = 200;

    /** The servers a round is under way on, in this process. */
    private static final Set<Integer> UNDER_WAY = ConcurrentHashMap.newKeySet();

    private static final JobRunnerGroup.Member SETTLING =
        RuntimeJobs.GROUP.member("borg-place-care", JobRunnerGroup.StopMode.CANCEL);

    private ComputerCare() {
    }

    /** How full a place is, as its people are told. */
    public enum Fullness {

        NEAR(80),

        /** New backups are refused, so that the one before it always ended whole. */
        FULL(98);

        private final int from;

        Fullness(int from) {
            this.from = from;
        }

        public @NonNull String token() {
            return BlastString.lower(this.name());
        }

        static @Nullable Fullness ofToken(@Nullable String token) {
            return BlastCollection.first(values(), each -> each.token().equals(token));
        }

        /** @return how full that is, null for less than either or for what is not known */
        static @Nullable Fullness of(@Nullable Long held, long limit) {
            return held == null || held * 100 < NEAR.from * limit ? null : held * 100 < FULL.from * limit ? NEAR : FULL;
        }
    }

    /** Owes a place its care: a computer wrote into it. It is given a moment later, or by the next sweep. */
    static void owe(int instanceId) {
        write(instanceId).assign(BackupPlaceModel.CARE_DUE_AT, Now.instant()).updateAll();
        // A stop of Hohenheim drops it: the place stays owed, and the next process' first sweep sees that.
        SETTLING.get().schedule(ComputerCare::everywhere, SETTLES.toMillis() + 500);
    }

    /** Cares for every place that is owed it, each server in a thread of its own: at every sweep and after a backup. */
    public static void everywhere() {
        Instant settled = Now.instant().minus(SETTLES);
        Set<Integer> places = new HashSet<>();
        for (Row place : Models.get(BackupPlaceModel.class).find().noCache()
                .where(BackupPlaceModel.REPOSITORY_ID.isNotNull()).all()) {
            Instant due = place.get(BackupPlaceModel.CARE_DUE_AT);
            if (due != null && !due.isAfter(settled) || due == null && place.get(BackupPlaceModel.CHECK_SINCE) != null) {
                places.add(place.get(BackupPlaceModel.INSTANCE_ID));
            }
        }
        if (places.isEmpty()) {
            return;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.TAKES_BACKUPS.eq(true)).all()) {
            int serverId = server.get(HostModel.ID);
            List<Row> here = Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(places))
                .where(InstanceModel.onServer(serverId)).all();
            if (here.isEmpty() || !UNDER_WAY.add(serverId)) {
                continue;
            }
            HandlerSupport.inBackgroundLogged("BACKUPS: care on " + server.get(HostModel.NAME), () -> {
                try {
                    ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, () -> {
                        for (Row app : here) {
                            tend(app.get(InstanceModel.ID), Now.instant().atZone(OfficeZone.office()).toLocalTime());
                        }
                    });
                } finally {
                    UNDER_WAY.remove(serverId);
                }
            });
        }
    }

    /** A place as its care finds it: what stands where, and what is known of it. */
    private record Tended(@NonNull Row app, @NonNull Row place, @NonNull VolumeOperations volumes, boolean copies,
                          BorgPlaceServe.@NonNull Place at) {

        int id() {
            return this.at.instanceId();
        }
    }

    /** @return the place, null while its folder is not established to be there, or nobody ever began it */
    private static @Nullable Tended find(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Row place = ComputerBackups.placeRow(instanceId);
        String repository = place == null ? null : place.get(BackupPlaceModel.REPOSITORY_ID);
        Row server = app == null ? null
            : Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        List<Row> folders = app == null || !ComputerBackupsKind.isPlace(app) ? List.of()
            : InstanceVolumes.declaredFor(instanceId);
        if (server == null || repository == null || folders.size() != 1) {
            return null;
        }
        StorageAreas.Area area = StorageAreas.ofVolume(folders.getFirst(), server);
        if (!AreaData.there(server, area)) {
            return null;
        }
        String serverName = server.get(HostModel.NAME);
        return new Tended(app, place, StorageAreas.operations(server, area), area.kind().supportsSnapshot(),
            new BorgPlaceServe.Place(instanceId, serverName, InstanceVolumes.hostPathOf(folders.getFirst(), serverName),
                ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)), repository));
    }

    /**
     * Gives one place what it is owed; what cannot be done now stays owed.
     *
     * @param now the time of the day, which the check of the stored blocks keeps to
     */
    public static void tend(int instanceId, @NonNull LocalTime now) {
        Tended place = find(instanceId);
        if (place == null) {
            return;
        }
        try (BorgPlaceKeeper keeper = BorgPlaceKeeper.take(place.at())) {
            // A stopped place may be moved or removed meanwhile: asked once nobody else can open it.
            Row app = keeper == null ? null : Models.get(InstanceModel.class).findById(instanceId);
            if (app == null || !InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS))) {
                return;
            }
            Instant due = place.place().get(BackupPlaceModel.CARE_DUE_AT);
            boolean checks = place.place().get(BackupPlaceModel.CHECK_SINCE) != null;
            if (due != null) {
                careAfterBackup(place, keeper);
                Instant checked = place.place().get(BackupPlaceModel.CHECKED_AT);
                if (!checks && (checked == null || checked.isBefore(Now.instant().minus(CHECK_EVERY)))) {
                    checks = true;
                    write(instanceId).assign(BackupPlaceModel.CHECK_SINCE, Now.instant()).updateAll();
                }
                write(instanceId).and(BackupPlaceModel.CARE_DUE_AT.eq(due))
                    .assign(BackupPlaceModel.CARE_DUE_AT, null).updateAll();
            }
            Duration slice = sliceAt(now);
            if (checks && slice != null) {
                check(place, keeper, slice);
            }
        } catch (IOException | RuntimeException failed) {
            Blast.log("BACKUPS: the place of app", instanceId, "is not cared for now -", failed.getMessage());
        }
    }

    private static void careAfterBackup(@NonNull Tended place, @NonNull BorgPlaceKeeper keeper) throws IOException {
        if (!place.copies()) {
            noteHeld(place, keeper.measure());
            return;
        }
        Row before = newestCopy(place.id());
        Row copy = copyNow(place);
        BorgPlaceKeeper.Kept kept = keeper.makeRoom();
        Long freed = kept.freed();
        copy.set(BackupPlaceCopyModel.HELD_BYTES, kept.before());
        copy.set(BackupPlaceCopyModel.FREED_BYTES, freed);
        Models.get(BackupPlaceCopyModel.class).save(copy);
        noteHeld(place, kept.after());
        if (freed != null && kept.before() != null && freed * 3 > kept.before()) {
            removed(place, freed, kept.before(), before);
        } else if (before != null && Objects.equals(freed, 0L) && sameDay(before, copy)
                && place.place().get(BackupPlaceModel.REMOVED_AT) == null) {
            // Nothing went since: this one holds all of that one.
            drop(place, before);
        }
        // A copy is needed until what went after it can no longer be put back: so for as long after the NEXT one was
        // taken, which for a computer that was away for weeks is much later than its own day.
        Instant old = Now.instant().minus(COPIES_FOR);
        Row next = null;
        for (Row each : copiesOf(place.id())) {
            if (next != null && next.get(BackupPlaceCopyModel.TAKEN_AT).isBefore(old)) {
                drop(place, each);
            }
            next = each;
        }
    }

    private static boolean sameDay(@NonNull Row one, @NonNull Row other) {
        return OfficeZone.dayOf(one.get(BackupPlaceCopyModel.TAKEN_AT))
            .equals(OfficeZone.dayOf(other.get(BackupPlaceCopyModel.TAKEN_AT)));
    }

    /** @return the row of a copy just taken; its row comes first, so a copy never stands where no record knows it */
    private static @NonNull Row copyNow(@NonNull Tended place) {
        BackupPlaceCopyModel copies = Models.get(BackupPlaceCopyModel.class);
        Row copy = copies.createEmptyRow();
        copy.set(BackupPlaceCopyModel.INSTANCE_ID, place.id());
        copy.set(BackupPlaceCopyModel.TAKEN_AT, Now.instant());
        copy.set(BackupPlaceCopyModel.HELD_BYTES, place.place().get(BackupPlaceModel.HELD_BYTES));
        copies.save(copy);
        try {
            place.volumes().hold(place.at().folder(), label(copy));
        } catch (RuntimeException untaken) {
            copies.delete(copy);
            throw untaken;
        }
        return copy;
    }

    private static @NonNull String label(@NonNull Row copy) {
        return "place-" + copy.get(BackupPlaceCopyModel.ID);
    }

    private static void drop(@NonNull Tended place, @NonNull Row copy) {
        place.volumes().deleteSnapshot(place.volumes().holdPath(place.at().folder(), label(copy)));
        Models.get(BackupPlaceCopyModel.class).delete(copy);
    }

    /** @return the copies of a place, the newest first */
    static @NonNull List<Row> copiesOf(int instanceId) {
        return Models.get(BackupPlaceCopyModel.class).find().noCache()
            .where(BackupPlaceCopyModel.INSTANCE_ID.eq(instanceId))
            .orderBy(BackupPlaceCopyModel.ID, SortOrder.DESC).all();
    }

    /** @return whether a place can be put back to anything */
    public static boolean hasCopies(int instanceId) {
        return !copiesOf(instanceId).isEmpty();
    }

    /** @return whether a large removal waits for an answer */
    public static boolean toldOfRemoval(int instanceId) {
        Row place = ComputerBackups.placeRow(instanceId);
        return place != null && place.get(BackupPlaceModel.REMOVED_AT) != null;
    }

    private static @Nullable Row newestCopy(int instanceId) {
        List<Row> copies = copiesOf(instanceId);
        return copies.isEmpty() ? null : copies.getFirst();
    }

    /** Keeps what a place holds now, and tells its people once when that is too much. */
    private static void noteHeld(@NonNull Tended place, @Nullable Long held) {
        if (held == null) {
            return;
        }
        long limit = place.at().limitMb() * 1_000_000;
        Fullness now = Fullness.of(held, limit);
        Fullness told = Fullness.ofToken(place.place().get(BackupPlaceModel.FULL_TOLD));
        write(place.id()).assign(BackupPlaceModel.HELD_BYTES, held)
            .assign(BackupPlaceModel.FULL_TOLD, now == null ? null : now.token()).updateAll();
        if (now != null && (told == null || told.compareTo(now) < 0)) {
            tell(place.app(), NotificationEvents.COMPUTER_PLACE_FULL,
                named("full_told_" + now.token(), place.app()).withArg("used", held).withArg("limit", limit),
                ComputerBackups.words("full_told_body"));
        }
    }

    private static void removed(@NonNull Tended place, long freed, long of, @Nullable Row before) {
        Row last = Models.get(BackupConnectionModel.class).find()
            .where(BackupConnectionModel.INSTANCE_ID.eq(place.id()))
            .where(BackupConnectionModel.OUTCOME.eq(Outcome.SERVED.token()))
            .orderBy(BackupConnectionModel.ID, SortOrder.DESC).first();
        Instant at = last == null ? Now.instant() : last.get(BackupConnectionModel.BEGAN_AT);
        String from = last == null ? null : last.get(BackupConnectionModel.ADDRESS);
        write(place.id()).assign(BackupPlaceModel.REMOVED_AT, at).assign(BackupPlaceModel.REMOVED_BYTES, freed)
            .assign(BackupPlaceModel.REMOVED_OF, of).assign(BackupPlaceModel.REMOVED_FROM, from).updateAll();
        tell(place.app(), NotificationEvents.COMPUTER_BACKUPS_REMOVED,
            named("removed_title", place.app()).withArg("removed", freed).withArg("of", of),
            removedDetail(at, from, before, before != null
                && !addedSince(Map.of(place.id(), before), Map.of(place.id(), at)).isEmpty()));
    }

    /**
     * @param copy  the newest copy from before the removal, null when there is none to put back
     * @param added whether the computer backed up between that copy and the removal ({@link #addedSince}), which no
     *              copy holds: only without it is it true that nothing is gone
     */
    static @NonNull Microcopy removedDetail(@NonNull Instant at, @Nullable String from, @Nullable Row copy,
                                            boolean added) {
        Microcopy said = ComputerBackups.words(copy == null ? "removed_for_good" : added ? "removed_partly"
            : "removed_detail").withArg("at", at).withArg("address", from == null ? "?" : from);
        return copy == null ? said : said.withArg("until", at.plus(COPIES_FOR))
            .withArg("copy", copy.get(BackupPlaceCopyModel.TAKEN_AT));
    }

    /**
     * The places whose computer wrote after the copy and before the removal. A copy is taken {@link #SETTLES} after a
     * backup, so a removal within that time follows a backup no copy holds.
     *
     * @param copies   per place the newest copy from before its removal
     * @param removals per place when the removal began
     */
    static @NonNull Set<Integer> addedSince(@NonNull Map<Integer, Row> copies, @NonNull Map<Integer, Instant> removals) {
        Set<Integer> added = new HashSet<>();
        if (copies.isEmpty()) {
            return added;
        }
        Instant first = copies.values().stream().map(copy -> copy.get(BackupPlaceCopyModel.TAKEN_AT))
            .min(Instant::compareTo).orElseThrow();
        for (Row connection : Models.get(BackupConnectionModel.class).find()
                .where(BackupConnectionModel.INSTANCE_ID.in(copies.keySet()))
                .where(BackupConnectionModel.OUTCOME.eq(Outcome.SERVED.token()))
                .where(BackupConnectionModel.ENDED_AT.gt(first)).all()) {
            int id = connection.get(BackupConnectionModel.INSTANCE_ID);
            if (connection.get(BackupConnectionModel.ENDED_AT).isAfter(copies.get(id).get(BackupPlaceCopyModel.TAKEN_AT))
                    && connection.get(BackupConnectionModel.BEGAN_AT).isBefore(removals.get(id))) {
                added.add(id);
            }
        }
        return added;
    }

    /** @return how long the check may read from now, null while it is the night's quiet hours or nearly */
    static @Nullable Duration sliceAt(@NonNull LocalTime now) {
        if (!now.isBefore(QUIET_FROM) && now.isBefore(QUIET_UNTIL)) {
            return null;
        }
        Duration left = now.isBefore(QUIET_FROM) ? Duration.between(now, QUIET_FROM) : SLICE;
        Duration slice = left.compareTo(SLICE) < 0 ? left : SLICE;
        return slice.compareTo(LEAST_SLICE) < 0 ? null : slice;
    }

    private static void check(@NonNull Tended place, @NonNull BorgPlaceKeeper keeper, @NonNull Duration slice)
            throws IOException {
        boolean damaged = place.place().get(BackupPlaceModel.DAMAGED_AT) != null;
        Instant since = place.place().get(BackupPlaceModel.CHECK_SINCE);
        switch (keeper.check(slice, since == null || since.isAfter(Now.instant().minus(GIVES_WAY_FOR)))) {
            case SOUND -> {
                write(place.id()).assign(BackupPlaceModel.CHECKED_AT, Now.instant())
                    .assign(BackupPlaceModel.CHECK_SINCE, null).assign(BackupPlaceModel.DAMAGED_AT, null).updateAll();
                if (damaged) {
                    Alerts.trySend(NotificationEvents.REPOSITORY_SOUND, about(place.id()),
                        named("sound_told", place.app()), null);
                }
            }
            case DAMAGED -> {
                // The next backup begins another whole check: what it finds then holds.
                write(place.id()).assign(BackupPlaceModel.DAMAGED_AT, Now.instant())
                    .assign(BackupPlaceModel.CHECK_SINCE, null).assign(BackupPlaceModel.CHECKED_AT, null).updateAll();
                if (!damaged) {
                    Alerts.trySend(NotificationEvents.REPOSITORY_DAMAGED, about(place.id()),
                        named("damaged_told", place.app()), ComputerBackups.words("damaged_detail"));
                }
            }
            case PART, NOTHING -> {
                // The next sweep goes on.
            }
        }
    }

    /**
     * Puts a place back as one of its copies holds it; how it stood until now is kept as a copy too.
     *
     * @param copyId the copy, null for the one from before the removal its people were told of
     * @return when the copy it stands as again was taken
     */
    public static @NonNull Instant putBack(int instanceId, @Nullable Integer copyId) {
        Row wanted = null;
        for (Row each : copiesOf(instanceId)) {
            if (copyId == null ? wanted == null && isBeforeRemoval(each, ComputerBackups.placeRow(instanceId))
                    : copyId.equals(each.get(BackupPlaceCopyModel.ID))) {
                wanted = each;
            }
        }
        if (wanted == null) {
            throw refused("computer_copy_gone");
        }
        Row copy = wanted;
        held(instanceId, (place, keeper) -> {
            copyNow(place);
            place.volumes().revert(place.at().folder(), place.volumes().holdPath(place.at().folder(), label(copy)));
            Instant to = copy.get(BackupPlaceCopyModel.TAKEN_AT);
            Row last = Models.get(BackupConnectionModel.class).find()
                .where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
                .where(BackupConnectionModel.OUTCOME.eq(Outcome.SERVED.token()))
                .where(BackupConnectionModel.ENDED_AT.lte(to)).orderBy(BackupConnectionModel.ID, SortOrder.DESC).first();
            answered(instanceId).assign(BackupPlaceModel.PUT_BACK_TO, to)
                .assign(BackupPlaceModel.FORGET_WORD, SecureTokens.randomHex(8))
                .assign(BackupPlaceModel.LAST_BACKUP_AT, last == null ? null : last.get(BackupConnectionModel.ENDED_AT))
                .updateAll();
            noteHeld(place, keeper.measure());
        });
        return copy.get(BackupPlaceCopyModel.TAKEN_AT);
    }

    /** @return whether a copy was taken before the removal the people of its place were told of, or none was told */
    static boolean isBeforeRemoval(@NonNull Row copy, @Nullable Row place) {
        Instant removed = place == null ? null : place.get(BackupPlaceModel.REMOVED_AT);
        return removed == null || copy.get(BackupPlaceCopyModel.TAKEN_AT).isBefore(removed);
    }

    /**
     * Frees what the computer removed at a person's word: every copy that still held it is given up now, and Borg then
     * frees it, which on a large place takes minutes, after this answered.
     */
    public static void makeRoom(int instanceId) {
        held(instanceId, (place, keeper) -> {
            for (Row copy : copiesOf(instanceId)) {
                drop(place, copy);
            }
            answered(instanceId).updateAll();
        });
        HandlerSupport.inBackgroundLogged("BACKUPS: room in the place of app " + instanceId, () ->
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, () ->
                held(instanceId, (place, keeper) -> noteHeld(place, keeper.makeRoom().after()))));
    }

    /** Leaves a removal as it is: its people meant it. */
    public static void leave(int instanceId) {
        answered(instanceId).updateAll();
    }

    private interface Work {
        void on(@NonNull Tended place, @NonNull BorgPlaceKeeper keeper) throws IOException;
    }

    private static void held(int instanceId, @NonNull Work work) {
        Tended place = find(instanceId);
        if (place == null) {
            throw refused("computer_place_away");
        }
        try (BorgPlaceKeeper keeper = BorgPlaceKeeper.take(place.at())) {
            if (keeper == null) {
                throw refused("computer_place_busy");
            }
            work.on(place, keeper);
        } catch (IOException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_place_failed")
                .withArg("reason", String.valueOf(failed.getMessage())));
        }
    }

    private static @NonNull Violations refused(@NonNull String key) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(key));
    }

    /** Removes the copies of a place whose folder goes for good, before its folder does. */
    public static void removeCopies(int instanceId) {
        List<Row> copies = copiesOf(instanceId);
        if (copies.isEmpty()) {
            return;
        }
        Tended place = find(instanceId);
        if (place == null) {
            throw refused("computer_place_away");
        }
        copies.forEach(copy -> drop(place, copy));
    }

    /** Tells the people of each place once when its computer falls silent, and once when it made a backup again. */
    public static void tellSilence(@NonNull Instant now) {
        for (Row place : Models.get(BackupPlaceModel.class).find().noCache().all()) {
            int instanceId = place.get(BackupPlaceModel.INSTANCE_ID);
            Row app = Models.get(InstanceModel.class).findById(instanceId);
            if (app == null || !ComputerBackupsKind.isPlace(app)) {
                continue;
            }
            Instant told = place.get(BackupPlaceModel.SILENT_TOLD_AT);
            Instant last = place.get(BackupPlaceModel.LAST_BACKUP_AT);
            Instant since = silentSince(app, place);
            if (told == null && since != null && daysOf(since, now) >= daysAllowed(app)) {
                write(instanceId).assign(BackupPlaceModel.SILENT_TOLD_AT, now).updateAll();
                tell(app, NotificationEvents.COMPUTER_SILENT,
                    named("silent_told", app).withArg("days", daysOf(since, now)), last == null
                        ? ComputerBackups.words("silent_never").withArg("at", since)
                        : ComputerBackups.words("silent_since").withArg("at", last));
            } else if (told != null && (since == null || last != null && last.isAfter(told))) {
                write(instanceId).assign(BackupPlaceModel.SILENT_TOLD_AT, null).updateAll();
                if (since != null) {
                    tell(app, NotificationEvents.COMPUTER_BACK, named("back_told", app),
                        ComputerBackups.words("back_detail").withArg("at", last));
                }
            }
        }
    }

    static long daysAllowed(@NonNull Row app) {
        return ComputerBackupsKind.presence(InstanceModel.settingsOf(app)).silentDays();
    }

    static long daysOf(@NonNull Instant since, @NonNull Instant now) {
        return Duration.between(since, now).toDays();
    }

    /**
     * @return since when nothing came: the last backup, or the key of a computer that never made one; null where none
     *         is expected, as its key was ended, its place is stopped or its drive is known to be away
     */
    static @Nullable Instant silentSince(@NonNull Row app, @NonNull Row place) {
        int instanceId = app.get(InstanceModel.ID);
        Row key = ComputerBackups.keyOf(instanceId);
        if (key == null || !InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS))
                || ComputerBackups.driveIsAway(app)) {
            return null;
        }
        Instant last = place.get(BackupPlaceModel.LAST_BACKUP_AT);
        return last == null ? key.get(SshKeyModel.CREATED_AT) : last;
    }

    /**
     * What is wrong with one place, as its people were told of it.
     *
     * @param grave whether backups are refused or damaged
     */
    public record Trouble(@NonNull Row place, boolean grave, @NonNull Microcopy title, @Nullable Microcopy detail) {
    }

    /** @return what is wrong with any place now, as stored: five reads at most, whatever their number */
    public static @NonNull List<Trouble> troubles(@NonNull Instant now) {
        Map<Integer, Row> places = new LinkedHashMap<>();
        Map<Integer, Instant> removals = new HashMap<>();
        for (Row place : Models.get(BackupPlaceModel.class).find().noCache().where(Criteria.anyOf(List.of(
                BackupPlaceModel.SILENT_TOLD_AT.isNotNull(), BackupPlaceModel.FULL_TOLD.eq(Fullness.FULL.token()),
                BackupPlaceModel.DAMAGED_AT.isNotNull(), BackupPlaceModel.REMOVED_AT.isNotNull()))).all()) {
            places.put(place.get(BackupPlaceModel.INSTANCE_ID), place);
            if (place.get(BackupPlaceModel.REMOVED_AT) != null) {
                removals.put(place.get(BackupPlaceModel.INSTANCE_ID), place.get(BackupPlaceModel.REMOVED_AT));
            }
        }
        if (places.isEmpty()) {
            return List.of();
        }
        Map<Integer, Row> goBackTo = new HashMap<>();
        if (!removals.isEmpty()) {
            for (Row copy : Models.get(BackupPlaceCopyModel.class).find().noCache()
                    .where(BackupPlaceCopyModel.INSTANCE_ID.in(removals.keySet()))
                    .orderBy(BackupPlaceCopyModel.ID, SortOrder.DESC).all()) {
                int its = copy.get(BackupPlaceCopyModel.INSTANCE_ID);
                if (isBeforeRemoval(copy, places.get(its))) {
                    goBackTo.putIfAbsent(its, copy);
                }
            }
        }
        Set<Integer> addedSince = addedSince(goBackTo, removals);
        List<Trouble> troubles = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(places.keySet()))
                .orderBy(InstanceModel.NAME, SortOrder.ASC).all()) {
            int id = app.get(InstanceModel.ID);
            Row place = places.get(id);
            if (place.get(BackupPlaceModel.DAMAGED_AT) != null) {
                troubles.add(new Trouble(app, true, named("damaged_told", app), ComputerBackups.words("damaged_detail")));
            }
            if (Fullness.FULL.token().equals(place.get(BackupPlaceModel.FULL_TOLD))) {
                troubles.add(new Trouble(app, true, named("full_told_full", app), ComputerBackups.words("full_told_body")));
            }
            Instant removed = place.get(BackupPlaceModel.REMOVED_AT);
            if (removed != null) {
                troubles.add(new Trouble(app, false, named("removed_title", app)
                    .withArg("removed", place.get(BackupPlaceModel.REMOVED_BYTES))
                    .withArg("of", place.get(BackupPlaceModel.REMOVED_OF)), removedDetail(removed,
                    place.get(BackupPlaceModel.REMOVED_FROM), goBackTo.get(id), addedSince.contains(id))));
            }
            if (place.get(BackupPlaceModel.SILENT_TOLD_AT) != null) {
                Instant last = place.get(BackupPlaceModel.LAST_BACKUP_AT);
                troubles.add(last == null ? new Trouble(app, false, named("never_told", app), null)
                    : new Trouble(app, false, named("silent_told", app).withArg("days", daysOf(last, now)),
                        ComputerBackups.words("silent_since").withArg("at", last)));
            }
        }
        return troubles;
    }

    /** @return whether somebody is told what is wrong with a place: who can do something about it */
    public static boolean isTold(@NonNull AccessContext reader, int instanceId) {
        return HohenheimAccess.hasInstanceCapability(reader, instanceId, HohenheimCapabilities.VIEW)
            && (HohenheimAccess.hasInstanceCapability(reader, instanceId, HohenheimCapabilities.BACKUPS)
                || HohenheimAccess.canManageInstance(reader, instanceId));
    }

    /**
     * Tells whoever a place belongs to: who connected its computer while he may still see the place, and everybody it is
     * shared with or whose project it is in who can do something about it; every administrator where that is nobody.
     *
     * AIDEV-NOTE: this Hohenheim tells its own people of its own places alone, and names no server in it, so nobody hears
     * through it of a linked server kept from him (ServerSight): that server tells of its own places itself.
     */
    private static void tell(@NonNull Row app, @NonNull NotificationEvents event, @NonNull Microcopy subject,
                             @Nullable Microcopy message) {
        int instanceId = app.get(InstanceModel.ID);
        Set<UUID> people;
        try {
            people = peopleOf(instanceId);
        } catch (RuntimeException unread) {
            // The caller noted already that it told them: said to the administrators, it is not lost.
            Blast.log("BACKUPS: whose place app", instanceId, "is could not be read -", unread.getMessage());
            people = Set.of();
        }
        if (people.isEmpty()) {
            Alerts.trySend(event, about(instanceId), subject, message);
        } else {
            Alerts.tryTell(people, event, about(instanceId), subject, message);
        }
    }

    /** @return the accounts {@link #tell} tells, none where those are nobody or too many to name */
    private static @NonNull Set<UUID> peopleOf(int instanceId) {
        Set<UUID> people = new HashSet<>();
        for (String capability : List.of(HohenheimCapabilities.BACKUPS, HohenheimCapabilities.MANAGE)) {
            CapabilityHolders holders = RecordCapabilities.recordScopedHolders(Zenit.getRecordCapabilityChecker(),
                InstanceModel.MODEL_ID, instanceId, capability, MOST_PEOPLE);
            if (!holders.bounded()) {
                return Set.of();
            }
            holders.holders().stream().filter(one -> one.equals(PrincipalRef.account(one.id())))
                .forEach(one -> people.add(one.id()));
        }
        // AIDEV-NOTE: who holds a project's things through his role there is in no grant of the app, so the lookup above
        // does not name him: he is asked himself, as whoever connected the computer is.
        Set<PrincipalRef> asked = new HashSet<>();
        Row project = Projects.projectOf(InstanceModel.MODEL_ID, instanceId);
        for (ProjectPeople.Person person : project == null ? List.<ProjectPeople.Person>of()
                : ProjectPeople.peopleOf(List.of(project)).getFirst()) {
            if (!person.invited() && person.subject().type() == GrantSubjectType.USER) {
                asked.add(PrincipalRef.account(person.subject().id()));
            }
        }
        AccessContext.livePrincipals(asked).forEach((one, person) -> {
            if (isTold(AccessContext.detached(person), instanceId)) {
                people.add(one.id());
            }
        });
        Row key = ComputerBackups.keyOf(instanceId);
        if (key != null) {
            people.add(key.get(SshKeyModel.USER_ID));
        }
        people.removeIf(account -> !maySee(account, instanceId));
        return people;
    }

    private static boolean maySee(@NonNull UUID account, int instanceId) {
        return AccessContext.livePrincipals(Set.of(PrincipalRef.account(account))).values().stream().anyMatch(person ->
            HohenheimAccess.hasInstanceCapability(person, instanceId, HohenheimCapabilities.VIEW));
    }

    private static @NonNull String about(int instanceId) {
        return Alerts.about(InstanceModel.MODEL_ID, instanceId);
    }

    private static @NonNull Microcopy named(@NonNull String key, @NonNull Row app) {
        return ComputerBackups.words(key).withArg("name", InstanceModel.nameOf(app));
    }

    /** @return the write that takes a told removal away as answered */
    private static @NonNull QueryBuilder<Row> answered(int instanceId) {
        return write(instanceId).assign(BackupPlaceModel.REMOVED_AT, null).assign(BackupPlaceModel.REMOVED_BYTES, null)
            .assign(BackupPlaceModel.REMOVED_OF, null).assign(BackupPlaceModel.REMOVED_FROM, null);
    }

    /** One place's named columns alone: a computer that tells, a sweep and a person write it at once. */
    static @NonNull QueryBuilder<Row> write(int instanceId) {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(instanceId));
    }
}
