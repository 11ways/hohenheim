package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.files.NfsOpenings;
import be.elevenways.hohenheim.server.host.AccessWalk;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Repair access of a shared folder (design D2, brief RA1): its preview, which counts what would change and changes
 * nothing, and its repair, a run of helper calls walking the folder in turn, each tallied on the folder's row, so its
 * read and page say when it last ran and what it changed, and an interrupted one goes on where it stopped; and the
 * folder's keeping of its own access (brief NA1), the same walk judging only what changed since its last one.
 *
 * AIDEV-NOTE: what an entry is given is the helper's alone (volume-repair, AccessWalk): the folder's group, or on a
 * pool of drives as they are each top folder's own when it is one of the folder's, the rights volume-share gives a new
 * folder, owners never changed, others' write taken away only when the operator's repair asked to close (its default)
 * and kept otherwise. This class only walks it in calls of at most {@link AccessWalk#CALL_ENTRIES} entries and
 * {@link AccessWalk#CALL_SECONDS} seconds and keeps the tally, whose {@link Tally#closes} the folder's keeping follows.
 *
 * AIDEV-NOTE: going on is by the helper's cursor, a path in the walk's sorted order: what was renamed behind it while
 * the repair ran is met by the next repair, which changes only what is still wrong (a repair run twice changes nothing
 * the second time).
 *
 * AIDEV-NOTE: what is made in a folder is right by itself through the default ACLs the walk and volume-share set
 * (measured for every way in, NA1); what no setting covers (a writer setting 0644 or 0600 itself, a chmod after
 * writing, a file moved in by rename keeping its old group) is met by {@link #keep}, hourly (KeepSharedFolderAccess).
 * Hourly, not as it happens: the walk costs about 1 s per 150,000 entries on Daystrom's disks and 36 s on Gobelijn's
 * (RA1's preview of audio), while a watch needs a resident root process and an inotify watch per directory (the
 * machine's limit is ~10,000 per 1.5 GiB of memory). It judges only entries whose ctime is from its last walk's start
 * on, which a chmod, a chown and a rename all set. What lay wrong before it walks too, the whole folder once, when an
 * app writing in it needs every entry to name it and the last whole walk did not (FolderStanding): never closing to
 * others, at a quiet moment, and by itself. Who an app is, is its RUNNING program (FolderReach).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AccessRepairs {

    /** How long a preview walks before it says what it saw of a folder too large to see whole in one call. */
    static final Duration PREVIEW_FOR = Duration.ofSeconds(45);

    /** How long one keeping of a folder walks before it leaves the rest of its walk to the next one. */
    static final Duration KEEP_FOR = Duration.ofMinutes(5);

    /** How long one keeping walks a whole folder that owes it before it leaves the rest to the next one. */
    static final Duration WHOLE_FOR = Duration.ofMinutes(30);

    /** The share of the last minute work stood waiting for a disk from which on a server is no quiet moment. */
    private static final double BUSY = 0.25;

    /** How long after an app's start its folders are looked at, so its image has switched to its own user by then. */
    public static final Duration SETTLES_IN = Duration.ofSeconds(40);

    /** {@link #SETTLES_IN}; null, on a test's scripted server, for no look at an app's start. */
    public static volatile @Nullable Duration settlesIn = SETTLES_IN;

    private static final JobRunnerGroup.Member LOOKS =
        RuntimeJobs.GROUP.member("hh-folder-access", JobRunnerGroup.StopMode.CANCEL);

    /** The folders an app's start asked a look at that did not begin yet. */
    private static final Set<Integer> LOOKING = ConcurrentHashMap.newKeySet();

    /** The examples a preview or a result names at most. */
    private static final int EXAMPLES = 3;

    private static final String DONE = "done";
    private static final String STOPPED = "stopped";
    private static final String FAILED = "failed";
    private static final String RUNNING = "running";

    /** The folders whose repair runs in this process now. */
    private static final Set<Integer> REPAIRING = ConcurrentHashMap.newKeySet();

    private AccessRepairs() {
    }

    /** What a running repair reports between its calls. */
    public interface Progress {

        /** The tally so far, after each call. */
        void walked(@NonNull Tally tally);

        /** @return whether someone asked the repair to stop */
        boolean stopRequested();
    }

    /**
     * The tally of one repair or preview, as the folder's row keeps it.
     *
     * @param top     the one top folder walked, null for the whole folder
     * @param closes  whether it takes others' write away; the folder's keeping does what its last repair did
     * @param state   done, stopped, failed or running
     * @param cursor  where it goes on; null once done
     * @param named   the entries given every group of a folder of several by name
     * @param every   the groups its walk had every entry name, empty when its helper named none (older than 57)
     * @param said    the helper's words for a failure, null for none
     * @param started when it started
     */
    public record Tally(@Nullable String top, boolean closes, @NonNull String state, @Nullable String cursor,
                        long walked, long entries, long groups, long modes, long acls, long named, long world,
                        long closed, long links, long other, long elsewhere, int drives,
                        @NonNull Map<String, Integer> tops, @NonNull Map<String, Integer> foreign,
                        @NonNull List<Integer> every, @NonNull List<AccessWalk.Sample> samples,
                        boolean absent, @Nullable String said, @NonNull Instant started) {

        static @NonNull Tally start(@Nullable String top, boolean closes) {
            return new Tally(top, closes, RUNNING, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, Map.of(), Map.of(),
                List.of(), List.of(), false, null, Now.instant());
        }

        /** @return this tally with one more call's counts, where that call left the walk */
        @NonNull Tally plus(@NonNull AccessWalk walk) {
            Map<String, Integer> walkedTops = new LinkedHashMap<>(this.tops);
            walkedTops.putAll(walk.tops());
            Map<String, Integer> left = new LinkedHashMap<>(this.foreign);
            left.putAll(walk.foreign());
            List<AccessWalk.Sample> examples = new ArrayList<>(this.samples);
            for (AccessWalk.Sample sample : walk.samples()) {
                if (examples.size() < EXAMPLES) examples.add(sample);
            }
            // Every call of the walk must have named them, or the walk as a whole did not.
            List<Integer> named = this.walked == 0 ? walk.every() : this.every.equals(walk.every()) ? this.every
                : List.of();
            String state = walk.refusal() != null ? FAILED : walk.next() == null ? DONE : RUNNING;
            return new Tally(this.top, this.closes, state, walk.refusal() != null ? this.cursorAfter(walk)
                : walk.next(), this.walked + walk.walked(), this.entries + walk.entries(),
                this.groups + walk.groups(), this.modes + walk.modes(), this.acls + walk.acls(),
                this.named + walk.named(), this.world + walk.world(), this.closed + walk.closed(),
                this.links + walk.links(), this.other + walk.other(), this.elsewhere + walk.elsewhere(),
                Math.max(this.drives, walk.drives()), walkedTops, left, named, List.copyOf(examples),
                this.absent || walk.absent(), walk.refusal(), this.started);
        }

        /** @return where a call that failed after a part of its walk leaves it: its cursor, else where it began */
        private @Nullable String cursorAfter(@NonNull AccessWalk walk) {
            return walk.next() != null ? walk.next() : this.cursor;
        }

        @NonNull Tally in(@NonNull String newState) {
            return new Tally(this.top, this.closes, newState, this.cursor, this.walked, this.entries, this.groups,
                this.modes, this.acls, this.named, this.world, this.closed, this.links, this.other, this.elsewhere,
                this.drives, this.tops, this.foreign, this.every, this.samples, this.absent, this.said, this.started);
        }

        /**
         * @return whether a repair of the same top folder, closing the same way, goes on from this one rather than
         *         starting again
         */
        boolean goesOn(@Nullable String asked, boolean close) {
            return !DONE.equals(this.state) && this.cursor != null && Objects.equals(this.top, asked)
                && this.closes == close;
        }

        @NonNull String json() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("top", this.top);
            map.put("closes", this.closes);
            map.put("state", this.state);
            map.put("cursor", this.cursor);
            map.put("walked", this.walked);
            map.put("entries", this.entries);
            map.put("groups", this.groups);
            map.put("modes", this.modes);
            map.put("acls", this.acls);
            map.put("named", this.named);
            map.put("world", this.world);
            map.put("closed", this.closed);
            map.put("links", this.links);
            map.put("other", this.other);
            map.put("elsewhere", this.elsewhere);
            map.put("drives", this.drives);
            map.put("tops", this.tops);
            map.put("foreign", this.foreign);
            map.put("every", this.every);
            map.put("absent", this.absent);
            map.put("said", this.said);
            map.put("started", this.started.toString());
            return Zenit.DRY.toJson(map);
        }

        /** @return the tally a row keeps, null for none or one this build cannot read */
        static @Nullable Tally of(@Nullable String stored) {
            if (stored == null || !(Zenit.DRY.parseJsonTree(stored) instanceof Map<?, ?> map)) {
                return null;
            }
            try {
                List<Integer> every = new ArrayList<>();
                if (map.get("every") instanceof List<?> listed) {
                    listed.forEach(group -> every.add((int) number(group)));
                }
                return new Tally(text(map.get("top")), Boolean.TRUE.equals(map.get("closes")),
                    Objects.requireNonNull(text(map.get("state"))), text(map.get("cursor")),
                    number(map.get("walked")), number(map.get("entries")), number(map.get("groups")),
                    number(map.get("modes")), number(map.get("acls")), number(map.get("named")),
                    number(map.get("world")), number(map.get("closed")), number(map.get("links")),
                    number(map.get("other")), number(map.get("elsewhere")), (int) number(map.get("drives")),
                    groups(map.get("tops")), groups(map.get("foreign")), List.copyOf(every), List.of(),
                    Boolean.TRUE.equals(map.get("absent")), text(map.get("said")),
                    Instant.parse(Objects.requireNonNull(text(map.get("started")))));
            } catch (RuntimeException unread) {
                return null;
            }
        }

        private static @Nullable String text(@Nullable Object value) {
            return value == null ? null : String.valueOf(value);
        }

        private static long number(@Nullable Object value) {
            return value instanceof Number number ? number.longValue() : 0L;
        }

        private static @NonNull Map<String, Integer> groups(@Nullable Object value) {
            Map<String, Integer> groups = new LinkedHashMap<>();
            if (value instanceof Map<?, ?> map) {
                map.forEach((name, group) -> groups.put(String.valueOf(name), (int) number(group)));
            }
            return groups;
        }
    }

    /** @return the tally of the folder's last repair, null while none ever ran */
    public static @Nullable Tally lastOf(@NonNull Row folder) {
        return Tally.of(folder.get(SharedFolderModel.ACCESS_REPAIR));
    }

    /**
     * Walks the folder, or its one top folder, counting what a repair would change, and changes nothing: one call after
     * another for at most {@link #PREVIEW_FOR}, what was not reached by then said so. A preview that closes names every
     * app given the folder with writes that would lose write by it, or of which that is not known
     * ({@link FolderReach}), and says such a repair is held for them.
     *
     * @param close   whether the repair previewed takes others' write away
     * @param despite the codes of the apps a closing repair is to close despite
     * @throws Violations for a folder on another machine, or one whose server's helper refused, in words
     */
    public static @NonNull Microcopy preview(@NonNull Row folder, @Nullable String asked, boolean close,
                                             @NonNull Collection<String> despite) {
        String top = topOf(asked);
        Instant until = Now.instant().plus(PREVIEW_FOR);
        Place place = placeOf(folder);
        AccessWalk.Users users = wantedOf(folder).walked(Set.of());
        Tally tally = Tally.start(top, close);
        do {
            AccessWalk walk = place.operations().walkAccess(place.path(), false, close, top, tally.cursor(),
                AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS, null, users);
            tally = tally.plus(walk);
            if (walk.refusal() != null) {
                throw Violations.ofForm(words("sf_repair_preview_refused").withArg("place", place(folder, top))
                    .withArg("reason", walk.refusal()));
            }
        } while (tally.cursor() != null && Now.instant().isBefore(until));
        Microcopy said = said(folder, tally, true);
        Microcopy held = close ? held(folder, despite, "sf_close_held_preview") : null;
        return held == null ? said : Microcopy.sentences(List.of(said, held));
    }

    /**
     * @return the words of a closing repair held by the apps that would lose write by it, or of which that is not
     *         known, less those named to close despite; null when none holds it. A closing walk has every entry name
     *         every group, and the user of each program in none of them, before others lose write, so each keeps write
     *         wherever the folder's area hands those names on.
     */
    private static @Nullable Microcopy held(@NonNull Row folder, @NonNull Collection<String> despite,
                                            @NonNull String key) {
        Boolean byName = FolderReach.takesGroupsByName(folder);
        List<FolderReach.Reach> holding = FolderReach.holding(FolderReach.of(folder, Boolean.TRUE.equals(byName)
            ? wantedOf(folder) : FolderNames.NONE), despite);
        return holding.isEmpty() ? null : FolderReach.heldWords(key, holding, FolderReach.groupsOf(folder), byName);
    }

    /**
     * @return whether the folder's last whole repair had every entry name every group the folder has now, so a
     *         program holding any one of them reaches all of it where the area hands those names on
     */
    public static boolean namesEveryGroup(@NonNull Row folder) {
        return namesOf(folder).groups().containsAll(FolderReach.groupsOf(folder));
    }

    /** @return whom every entry of the folder names since its last whole walk, a person's or its own */
    public static @NonNull FolderNames namesOf(@NonNull Row folder) {
        return standingOf(folder).names();
    }

    /**
     * @return how the folder stands as stored; a whole repair of before the standing was kept is its last whole walk
     */
    private static @NonNull FolderStanding standingOf(@NonNull Row folder) {
        Kept kept = keptOf(folder);
        FolderStanding standing = kept == null ? FolderStanding.NEW : kept.standing();
        Tally tally = lastOf(folder);
        return standing.aim() != null || tally == null || tally.top() != null || !DONE.equals(tally.state())
            || tally.every().isEmpty() ? standing
            : standing.begun(FolderNames.of(tally.every(), Set.of())).ended(tally.started());
    }

    /** @return whom every entry must name for the apps writing in the folder now, their programs read */
    private static @NonNull FolderNames wantedOf(@NonNull Row folder) {
        return standingOf(folder).read(FolderReach.of(folder, FolderNames.NONE)).wanted(FolderReach.groupsOf(folder));
    }

    /**
     * Repairs the folder's access, or its one top folder's, in calls, each tallied on the folder's row; goes on where
     * the last repair of the same top folder, closing the same way, stopped, if it did not end. A repair that closes is
     * refused before it walks while an app given the folder with writes would lose write by it, or while that is not
     * known of one, unless that app is named in {@code despite}.
     *
     * @param close   whether others lose write too; the folder's keeping does the same from then on
     * @param despite the codes of the apps to close despite
     * @return what it changed, in words
     * @throws Violations when it was held, stopped, a call failed (a drive away, the helper refused) or another repair
     *                    of the folder runs, in words naming how far it got
     */
    public static @NonNull Microcopy repair(@NonNull Row folder, @Nullable String asked, boolean close,
                                            @NonNull Collection<String> despite, @NonNull Progress progress) {
        String top = topOf(asked);
        int folderId = folder.get(SharedFolderModel.ID);
        Place place = placeOf(folder);
        Microcopy held = close ? held(folder, despite, "sf_close_held") : null;
        if (held != null) {
            throw Violations.ofForm(held);
        }
        if (!REPAIRING.add(folderId)) {
            throw Violations.ofForm(words("sf_repair_busy").withArg("folder", nameOf(folder)));
        }
        try {
            Tally last = lastOf(folder);
            Row stored = asStored(folder);
            FolderNames wanted = wantedOf(stored);
            FolderStanding begun = standingOf(stored).begun(wanted);
            boolean resumed = last != null && last.goesOn(top, close);
            Tally tally = resumed ? last.in(RUNNING) : Tally.start(top, close);
            AccessWalk.Users users = wanted.walked(top == null ? begun.leaving() : Set.of());
            while (true) {
                if (progress.stopRequested()) {
                    store(folderId, tally.in(STOPPED), true);
                    throw Violations.ofForm(words("sf_repair_stopped").withArg("place", place(folder, top))
                        .withArg("walked", tally.walked()).withArg("entries", tally.entries()));
                }
                AccessWalk walk;
                try {
                    walk = place.operations().walkAccess(place.path(), true, close, top, tally.cursor(),
                        AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS, null, users);
                } catch (RuntimeException unanswered) {
                    // No answer is no walk: what this call did is not known, and the repair is no longer running.
                    store(folderId, tally.in(FAILED), true);
                    throw unanswered;
                }
                tally = tally.plus(walk);
                if (walk.absent()) {
                    // Nothing was walked: the folder holds no such top folder, and its last repair stays its last.
                    throw Violations.ofForm(words("sf_repair_absent").withArg("folder", nameOf(folder))
                        .withArg("top", Objects.requireNonNull(top)));
                }
                if (walk.refusal() != null) {
                    store(folderId, tally, true);
                    throw Violations.ofForm(words("sf_repair_failed").withArg("place", place(folder, top))
                        .withArg("walked", tally.walked()).withArg("entries", tally.entries())
                        .withArg("reason", walk.refusal()));
                }
                store(folderId, tally, tally.cursor() == null);
                progress.walked(tally);
                if (tally.cursor() == null) {
                    if (top == null && !resumed) {
                        // Whom the first half of one that went on named is not known: the folder's own keeping asks.
                        standStored(folder, begun.ended(Now.instant()));
                    }
                    Microcopy done = said(folder, tally, false);
                    return resumed ? Microcopy.sentences(List.of(words("sf_repair_went_on")
                        .withArg("at", tally.started()), done)) : done;
                }
            }
        } finally {
            REPAIRING.remove(folderId);
        }
    }

    /** @return what a running repair has done so far, the line its run shows */
    public static @NonNull Microcopy running(@NonNull Row folder, @NonNull Tally tally) {
        return words("sf_repair_running").withArg("place", place(folder, tally.top()))
            .withArg("walked", tally.walked()).withArg("entries", tally.entries());
    }

    /** @return when the folder's last repair ran and what it changed, null while none ever ran */
    public static @Nullable Microcopy lastWords(@NonNull Row folder) {
        Tally tally = lastOf(folder);
        if (tally == null) {
            return null;
        }
        Instant ended = folder.get(SharedFolderModel.ACCESS_REPAIRED_AT);
        Microcopy place = place(folder, tally.top());
        return switch (tally.state()) {
            case DONE -> words("sf_repair_read_done").withArg("at", ended == null ? tally.started() : ended)
                .withArg("place", place).withArg("walked", tally.walked()).withArg("entries", tally.entries());
            case RUNNING -> words("sf_repair_read_running").withArg("at", tally.started()).withArg("place", place)
                .withArg("walked", tally.walked()).withArg("entries", tally.entries());
            default -> words("sf_repair_read_stopped").withArg("at", ended == null ? tally.started() : ended)
                .withArg("place", place).withArg("walked", tally.walked()).withArg("entries", tally.entries());
        };
    }

    // -- keeping ------------------------------------------------------------------------------------------------------

    /**
     * How a folder keeps its own access, as its row keeps it (JSON).
     *
     * @param since    from when on a changed entry is judged: the start of its last walk that ended
     * @param cursor   where the walk under way goes on; null between walks
     * @param walking  when the walk under way started; null between walks
     * @param changing what the walk under way changed so far
     * @param rightAt  when the last walk that changed something ended; null while none did
     * @param right    what that walk changed
     * @param said     why its last call could not walk, null when it could
     * @param standing how it stands toward the apps writing in it, and the whole walk it owes them
     */
    public record Kept(@NonNull Instant since, @Nullable String cursor, @Nullable Instant walking, long changing,
                       @Nullable Instant rightAt, long right, @Nullable String said,
                       @NonNull FolderStanding standing) {

        @NonNull Kept with(@NonNull FolderStanding now) {
            return new Kept(this.since, this.cursor, this.walking, this.changing, this.rightAt, this.right, this.said,
                now);
        }

        /** @return this keeping with the walk under way given up: the next one begins at the folder itself */
        @NonNull Kept afresh() {
            return new Kept(this.since, null, null, 0, this.rightAt, this.right, this.said, this.standing);
        }

        /** @return the keeping of a folder that never walked: its first walk judges what changed since it was made */
        static @NonNull Kept first(@NonNull Row folder) {
            Instant made = folder.get(SharedFolderModel.CREATED_AT);
            return new Kept(made == null ? Now.instant() : made, null, null, 0, null, 0, null, FolderStanding.NEW);
        }

        @NonNull String json() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("since", this.since.toString());
            map.put("cursor", this.cursor);
            map.put("walking", this.walking == null ? null : this.walking.toString());
            map.put("changing", this.changing);
            map.put("right_at", this.rightAt == null ? null : this.rightAt.toString());
            map.put("right", this.right);
            map.put("said", this.said);
            map.put("standing", this.standing.map());
            return Zenit.DRY.toJson(map);
        }

        /** @return the keeping a row holds, null for none or one this build cannot read */
        static @Nullable Kept of(@Nullable String stored) {
            if (stored == null || !(Zenit.DRY.parseJsonTree(stored) instanceof Map<?, ?> map)) {
                return null;
            }
            try {
                return new Kept(Instant.parse(Objects.requireNonNull(Tally.text(map.get("since")))),
                    Tally.text(map.get("cursor")), instant(map.get("walking")), Tally.number(map.get("changing")),
                    instant(map.get("right_at")), Tally.number(map.get("right")), Tally.text(map.get("said")),
                    FolderStanding.of(map.get("standing")));
            } catch (RuntimeException unread) {
                return null;
            }
        }

        private static @Nullable Instant instant(@Nullable Object value) {
            return value == null ? null : Instant.parse(String.valueOf(value));
        }
    }

    /** @return how the folder keeps its own access, null while it never walked for it */
    public static @Nullable Kept keptOf(@NonNull Row folder) {
        return Kept.of(folder.get(SharedFolderModel.ACCESS_KEPT));
    }

    /**
     * Has every folder of a server's own storage keep its own access ({@link #keep}), skipping a server set apart or
     * whose shell is not its own machine, as the drives' checks do.
     *
     * @return the folders that keep it; one whose keeping a person switched off is only looked at
     */
    public static int keepAll() {
        int walked = 0;
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache().all()) {
            if (RemoteFolders.isRemote(folder)) {
                continue;
            }
            Row server = SharedFolders.serverOf(folder);
            if (server == null || server.get(HostModel.QUARANTINED_AT) != null || !HostReadings.measurable(server)) {
                continue;
            }
            try {
                keep(folder);
            } catch (RuntimeException failed) {
                // One folder's trouble never keeps the others from theirs; the next keeping tries it again.
                Blast.log("FOLDER ACCESS: the keeping of shared folder", folder.get(SharedFolderModel.ID), "failed -",
                    failed);
            }
            if (!Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS))) {
                walked++;
            }
        }
        return walked;
    }

    /**
     * Has the folders an app writes in looked at once its program settled: a folder that then owes a whole walk begins
     * it, one that owes none is left to its hourly keeping. An app that starts is every way a new program comes to a
     * folder: given it, updated, or set to another user or group.
     *
     * @param workload the app's own record, or its release's
     */
    static void appStarted(@NonNull Row workload) {
        if (settlesIn == null) {
            return;
        }
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(ApplicationReleases.linkOwnerOf(workload))) {
            if (Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))) {
                writerCame(use.get(SharedFolderUseModel.FOLDER_ID));
            }
        }
    }

    /**
     * Has a folder looked at once its new writer settled ({@link #appStarted}), a computer it was just opened to by NFS
     * too: what was in it before has to give the folder's access to what that writer makes.
     */
    public static void writerCame(int folderId) {
        Duration wait = settlesIn;
        if (wait == null || !LOOKING.add(folderId)) {
            return;
        }
        Datasource datasource = Db.currentOrDefault();
        try {
            LOOKS.get().schedule(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.FOLDER_ACCESS,
                () -> HandlerSupport.inScope(datasource, () -> settled(folderId))), wait.toMillis());
        } catch (IllegalStateException stopped) {
            // The runtime stops: the keeping at the next start looks.
            LOOKING.remove(folderId);
        }
    }

    private static void settled(int folderId) {
        LOOKING.remove(folderId);
        try {
            Row folder = Models.get(SharedFolderModel.class).findById(folderId);
            Row server = folder == null || RemoteFolders.isRemote(folder) ? null : SharedFolders.serverOf(folder);
            if (server != null && server.get(HostModel.QUARANTINED_AT) == null && HostReadings.measurable(server)) {
                keep(folder, false);
            }
        } catch (RuntimeException failed) {
            Blast.log("FOLDER ACCESS: the look at shared folder", folderId, "failed -", failed);
        }
    }

    /**
     * Puts right what changed in the folder since its last walk ended: the walk of a repair judging only entries whose
     * ctime is from then on, closing to others as the folder's last repair did (never for one never repaired so), for
     * at most {@link #KEEP_FOR}, going on at its next call where it stopped. A folder that owes its apps a whole walk
     * ({@link FolderStanding}) judges every entry instead, once, never closing. Then the kernel says which of its apps
     * may write in it ({@link RefusedApps}). A repair of the folder running now leaves it as it stands.
     *
     * @return how the folder keeps its access now
     */
    public static @NonNull Kept keep(@NonNull Row folder) {
        return keep(folder, true);
    }

    /** @param hourly whether what changed is walked too; without it only a whole walk that is owed */
    private static @NonNull Kept keep(@NonNull Row asked, boolean hourly) {
        int folderId = asked.get(SharedFolderModel.ID);
        if (!REPAIRING.add(folderId)) {
            return Objects.requireNonNullElseGet(keptOf(asked), () -> Kept.first(asked));
        }
        try {
            Row folder = asStored(asked);
            Place place;
            Kept kept = Objects.requireNonNullElseGet(keptOf(folder), () -> Kept.first(folder));
            try {
                place = placeOf(folder);
            } catch (RuntimeException unplaced) {
                return keepStored(folderId, said(kept, unplaced));
            }
            Row server = Objects.requireNonNull(SharedFolders.serverOf(folder), "a shared folder's server");
            List<FolderReach.Reach> apps = FolderReach.of(folder, FolderNames.NONE);
            FolderStanding standing = standingOf(folder).read(apps);
            FolderNames wanted = standing.wanted(FolderReach.groupsOf(folder));
            boolean keeps = !Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS));
            boolean writes = apps.stream().anyMatch(app -> app.program() != null) || NfsOpenings.writtenBy(folderId);
            boolean owes = standing.owes(wanted, writes, Now.instant());
            standing = standing.owed(!owes ? null : standing.owedSince() != null ? standing.owedSince()
                : Now.instant());
            boolean whole = keeps && owes && (standing.walking(wanted) || mayBegin(server, place, apps, standing));
            if (whole && !standing.walking(wanted)) {
                standing = standing.begun(wanted);
                kept = kept.afresh();
            } else if (!whole && standing.aim() != null && standing.namedAt() == null) {
                // Where a whole walk that waits stopped is no place a walk of what changed goes on from.
                kept = kept.afresh();
            }
            kept = kept.with(standing);
            if (!keeps) {
                return keepStored(folderId, looked(folder, server, place, apps, kept, RefusedApps.Why.OFF, null));
            }
            if (!whole && !hourly) {
                return keepStored(folderId, owes ? looked(folder, server, place, apps, kept, RefusedApps.Why.NOW, null)
                    : kept);
            }
            kept = walked(folder, place, kept, wanted, whole);
            RefusedApps.Why why = kept.said() != null ? RefusedApps.Why.FAILED
                : kept.standing().owedSince() != null || kept.cursor() != null ? RefusedApps.Why.NOW
                : RefusedApps.Why.DENIED;
            Instant until = Now.instant();
            RefusedApps.Look look = look(place, apps, kept, why, until);
            if (why == RefusedApps.Why.DENIED
                    && look.refused().stream().anyMatch(refusal -> refusal.why() == RefusedApps.Why.DENIED)) {
                // A writer may have set one otherwise behind the walk: put right once more before it is said.
                kept = walked(folder, place, kept, wanted, false);
                look = look(place, apps, kept, why, until);
            }
            return keepStored(folderId, said(folder, server, apps, kept, look));
        } finally {
            REPAIRING.remove(folderId);
        }
    }

    /**
     * @return whether a whole walk begins now: while the server's drives are quiet or how busy they are is not known,
     *         when an app is refused as it stands, or when it waited for a quiet moment a day
     */
    private static boolean mayBegin(@NonNull Row server, @NonNull Place place, @NonNull List<FolderReach.Reach> apps,
                                    @NonNull FolderStanding standing) {
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        Double waiting = usage == null ? null : usage.waitingDisk();
        Instant since = standing.owedSince();
        return waiting == null || waiting < BUSY
            || since != null && since.plus(FolderStanding.AT_LATEST).isBefore(Now.instant())
            || !RefusedApps.look(place.operations(), place.path(), apps, null, RefusedApps.Why.NOW,
                standing.refused()).refused().isEmpty();
    }

    /** One keeping's walk: the whole folder, or what changed in it since the last walk that ended. */
    private static @NonNull Kept walked(@NonNull Row folder, @NonNull Place place, @NonNull Kept kept,
                                        @NonNull FolderNames wanted, boolean whole) {
        int folderId = folder.get(SharedFolderModel.ID);
        FolderStanding standing = kept.standing();
        Tally repaired = lastOf(folder);
        boolean close = !whole && repaired != null && repaired.closes();
        AccessWalk.Users users = wanted.walked(whole ? standing.leaving() : Set.of());
        Instant started = kept.walking() != null ? kept.walking() : Now.instant();
        String cursor = kept.cursor();
        long changing = kept.walking() != null ? kept.changing() : 0;
        Instant until = Now.instant().plus(whole ? WHOLE_FOR : KEEP_FOR);
        while (true) {
            AccessWalk walk;
            try {
                walk = place.operations().walkAccess(place.path(), true, close, null, cursor, AccessWalk.CALL_ENTRIES,
                    AccessWalk.CALL_SECONDS, whole ? null : kept.since(), users);
            } catch (RuntimeException unanswered) {
                // No answer is no walk: what this call did is not known; the next keeping walks from here again.
                return said(new Kept(kept.since(), cursor, started, changing, kept.rightAt(), kept.right(), null,
                    standing), unanswered);
            }
            changing += walk.entries();
            String refusal = walk.refusal() != null ? walk.refusal()
                // A helper that does not say whom it had every entry name named each entry's own group alone.
                : whole && !walk.every().containsAll(wanted.groups()) ? PrivilegedHelper.TOO_OLD : null;
            if (refusal != null) {
                return new Kept(kept.since(), walk.next() != null ? walk.next() : cursor, started, changing,
                    kept.rightAt(), kept.right(), refusal, standing);
            }
            cursor = walk.next();
            if (cursor == null) {
                boolean changed = changing > 0;
                return new Kept(started, null, null, 0, changed ? Now.instant() : kept.rightAt(),
                    changed ? changing : kept.right(), null, whole ? standing.ended(Now.instant()) : standing);
            }
            Kept further = new Kept(kept.since(), cursor, started, changing, kept.rightAt(), kept.right(), null,
                standing);
            if (!Now.instant().isBefore(until)) {
                return further;
            }
            if (whole) {
                // Hohenheim may stop at any moment of a long walk: the next one goes on from here.
                keepStored(folderId, further);
            }
        }
    }

    private static @NonNull Kept said(@NonNull Kept kept, @NonNull RuntimeException why) {
        return new Kept(kept.since(), kept.cursor(), kept.walking(), kept.changing(), kept.rightAt(), kept.right(),
            Objects.toString(why.getMessage(), why.toString()), kept.standing());
    }

    private static RefusedApps.@NonNull Look look(@NonNull Place place, @NonNull List<FolderReach.Reach> apps,
                                                  @NonNull Kept kept, RefusedApps.@NonNull Why why,
                                                  @Nullable Instant before) {
        return RefusedApps.look(place.operations(), place.path(), apps, before, why, kept.standing().refused());
    }

    /** @return the keeping with what a look found, its alerts sent */
    private static @NonNull Kept said(@NonNull Row folder, @NonNull Row server,
                                      @NonNull List<FolderReach.Reach> apps, @NonNull Kept kept,
                                      RefusedApps.@NonNull Look look) {
        RefusedApps.alert(folder, server, look, kept.said(), apps);
        return kept.with(kept.standing().refusing(look.refused()));
    }

    private static @NonNull Kept looked(@NonNull Row folder, @NonNull Row server, @NonNull Place place,
                                        @NonNull List<FolderReach.Reach> apps, @NonNull Kept kept,
                                        RefusedApps.@NonNull Why why, @Nullable Instant before) {
        return said(folder, server, apps, kept, look(place, apps, kept, why, before));
    }

    /** Stores the standing alone, a repair's: what the folder's own keeping walks stays as it is, its whole walk ended. */
    private static void standStored(@NonNull Row folder, @NonNull FolderStanding standing) {
        Row stored = asStored(folder);
        Kept kept = Objects.requireNonNullElseGet(keptOf(stored), () -> Kept.first(stored));
        keepStored(folder.get(SharedFolderModel.ID), (kept.standing().namedAt() == null ? kept.afresh() : kept)
            .with(standing));
    }

    /**
     * @param area the area the folder lives on, null where its server has none
     * @return the read's one line of what is made in the folder: that it takes the folder's access, and when the
     *         folder last put something right by itself; null for a folder on another machine or one whose row holds
     *         no group (a hand-seeded row), whose entries take no group
     */
    public static @Nullable Microcopy keptWords(@NonNull Row folder, StorageAreas.@Nullable Area area) {
        if (RemoteFolders.isRemote(folder) || folder.get(SharedFolderModel.GROUP_ID) == null) {
            return null;
        }
        // A folder made of files as they were (a pool's) takes its access below its folders only once a whole
        // repair walked them: until then the line says where it holds, never more than is known.
        Tally repaired = lastOf(folder);
        FolderStanding standing = standingOf(folder);
        boolean whole = standing.namedAt() != null
            || repaired != null && repaired.top() == null && DONE.equals(repaired.state());
        boolean asTheyWere = area != null && area.kind().adoptsFiles();
        Microcopy inherits = words(asTheyWere && !whole ? "sf_kept_inherits_walked" : "sf_kept_inherits");
        Kept kept = keptOf(folder);
        Microcopy keeps;
        List<Microcopy> said = new ArrayList<>();
        said.add(inherits);
        if (Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS))) {
            keeps = words("sf_kept_off");
        } else if (kept != null && kept.said() != null) {
            keeps = words("sf_kept_refused").withArg("reason", kept.said());
        } else if (kept != null && kept.rightAt() != null) {
            keeps = words("sf_kept_at").withArg("at", kept.rightAt()).withArg("entries", kept.right());
        } else {
            keeps = words("sf_kept_never");
        }
        // What turns up open to anyone is closed by the keeping only of a folder whose last repair closed so.
        said.add(keeps);
        if (!Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS))) {
            if (repaired != null && repaired.closes()) {
                said.add(words("sf_kept_closes"));
            }
            if (standing.owedSince() != null) {
                said.add(words("sf_kept_owes"));
            }
        }
        Map<Integer, String> names = RefusedApps.namesOf(standing.refused().stream().map(RefusedApps.Refusal::app)
            .toList());
        for (RefusedApps.Refusal refusal : standing.refused()) {
            String app = names.get(refusal.app());
            if (app != null) {
                said.add(RefusedApps.words(refusal, app, folder, kept == null ? null : kept.said()));
            }
        }
        return Microcopy.sentences(said);
    }

    // -- the folder ---------------------------------------------------------------------------------------------------

    /** Where a folder is walked: its place on its server and the operations of the area it lives on. */
    private record Place(@NonNull String path, @NonNull VolumeOperations operations) {
    }

    private static @NonNull Place placeOf(@NonNull Row folder) {
        Row server = SharedFolders.serverOf(folder);
        if (RemoteFolders.isRemote(folder) || server == null) {
            throw Violations.ofForm(words("sf_repair_remote").withArg("folder", nameOf(folder)));
        }
        StorageAreas.Area area = SharedFolders.areaOf(folder, server);
        return new Place(SharedFolders.pathOn(area, folder.get(SharedFolderModel.NAME)),
            StorageAreas.operations(server, area));
    }

    /** @return the top folder asked for, null for the whole folder */
    private static @Nullable String topOf(@Nullable String asked) {
        return asked == null || asked.isBlank() ? null : asked.trim();
    }

    /** @return the folder as stored now, read while its walk is held: what another look stored is never written over */
    private static @NonNull Row asStored(@NonNull Row folder) {
        return Objects.requireNonNullElse(Models.get(SharedFolderModel.class).find().noCache()
            .where(SharedFolderModel.ID.eq(folder.get(SharedFolderModel.ID))).first(), folder);
    }

    private static void store(int folderId, @NonNull Tally tally, boolean ended) {
        var update = Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
            .assign(SharedFolderModel.ACCESS_REPAIR, tally.json());
        if (ended) {
            update = update.assign(SharedFolderModel.ACCESS_REPAIRED_AT, Now.instant());
        }
        update.updateAll();
    }

    private static @NonNull Kept keepStored(int folderId, @NonNull Kept kept) {
        Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
            .assign(SharedFolderModel.ACCESS_KEPT, kept.json()).updateAll();
        return kept;
    }

    // -- words --------------------------------------------------------------------------------------------------------

    /** @return what a preview found, or what a repair changed, with what it left alone and a few examples */
    private static @NonNull Microcopy said(@NonNull Row folder, @NonNull Tally tally, boolean preview) {
        Microcopy place = place(folder, tally.top());
        if (tally.absent()) {
            return words("sf_repair_absent").withArg("folder", nameOf(folder))
                .withArg("top", Objects.requireNonNull(tally.top()));
        }
        List<Microcopy> said = new ArrayList<>();
        said.add(words(preview ? "sf_repair_preview" : "sf_repair_done").withArg("place", place)
            .withArg("walked", tally.walked()).withArg("entries", tally.entries()).withArg("groups", tally.groups())
            .withArg("modes", tally.modes()).withArg("acls", tally.acls()));
        if (tally.drives() > 1) {
            said.add(words("sf_repair_drives").withArg("drives", tally.drives()));
        }
        if (tally.every().size() > 1) {
            said.add(words(preview ? "sf_repair_naming" : "sf_repair_named").withArg("named", tally.named())
                .withArg("groups", String.join(", ", tally.every().stream().map(String::valueOf).toList())));
        }
        tally.foreign().forEach((name, group) -> said.add(words("sf_repair_foreign").withArg("name", name)
            .withArg("group", String.valueOf(group))));
        if (tally.closes()) {
            said.add(words(preview ? "sf_repair_closing" : "sf_repair_closed").withArg("closed", tally.closed()));
        }
        said.add(words("sf_repair_kept").withArg("world", tally.world()).withArg("links", tally.links())
            .withArg("other", tally.other()).withArg("elsewhere", tally.elsewhere()));
        for (AccessWalk.Sample sample : tally.samples()) {
            String key = sample.closed() ? "sf_repair_example_closed"
                : sample.acl() ? "sf_repair_example_acl" : "sf_repair_example";
            said.add(words(key).withArg("path", sample.path().isEmpty() ? nameOf(folder) : sample.path())
                .withArg("from", String.valueOf(sample.from())).withArg("to", String.valueOf(sample.to()))
                .withArg("fromMode", sample.fromMode()).withArg("toMode", sample.toMode()));
        }
        if (preview && tally.cursor() != null) {
            said.add(words("sf_repair_partial").withArg("walked", tally.walked())
                .withArg("seconds", PREVIEW_FOR.toSeconds()));
        }
        if (preview) {
            said.add(words("sf_repair_nothing_changed"));
        }
        return Microcopy.sentences(said);
    }

    /** @return "videos in tardis", or "tardis" for the whole folder */
    private static @NonNull Microcopy place(@NonNull Row folder, @Nullable String top) {
        return top == null ? words("sf_repair_place").withArg("folder", nameOf(folder))
            : words("sf_repair_place_top").withArg("folder", nameOf(folder)).withArg("top", top);
    }

    private static @NonNull String nameOf(@NonNull Row folder) {
        return String.valueOf((Object) folder.get(SharedFolderModel.NAME));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SHARED_FOLDER.of(key);
    }
}
