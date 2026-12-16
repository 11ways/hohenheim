package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.AccessWalk;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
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
 * on, which a chmod, a chown and a rename all set; what lay wrong before is an operator's Repair access, never this.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AccessRepairs {

    /** How long a preview walks before it says what it saw of a folder too large to see whole in one call. */
    static final Duration PREVIEW_FOR = Duration.ofSeconds(45);

    /** How long one keeping of a folder walks before it leaves the rest of its walk to the next one. */
    static final Duration KEEP_FOR = Duration.ofMinutes(5);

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
        Tally tally = Tally.start(top, close);
        do {
            AccessWalk walk = place.operations().walkAccess(place.path(), false, close, top, tally.cursor(),
                AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS, null);
            tally = tally.plus(walk);
            if (walk.refusal() != null) {
                throw Violations.ofForm(words("sf_repair_preview_refused").withArg("place", place(folder, top))
                    .withArg("reason", walk.refusal()));
            }
        } while (tally.cursor() != null && Now.instant().isBefore(until));
        Microcopy said = said(folder, tally, true);
        Microcopy held = close ? held(folder, despite, "sf_close_held_preview") : null;
        return held == null ? said : CmsMicrocopy.sentences(List.of(said, held));
    }

    /**
     * @return the words of a closing repair held by the apps that would lose write by it, or of which that is not
     *         known, less those named to close despite; null when none holds it. A closing walk has every entry name
     *         every group before others lose write, so a program holding any one of them keeps write wherever the
     *         folder's area hands those names on.
     */
    private static @Nullable Microcopy held(@NonNull Row folder, @NonNull Collection<String> despite,
                                            @NonNull String key) {
        Boolean byName = FolderReach.takesGroupsByName(folder);
        List<FolderReach.Reach> holding = FolderReach.holding(FolderReach.of(folder, Boolean.TRUE.equals(byName)),
            despite);
        return holding.isEmpty() ? null : FolderReach.heldWords(key, holding, FolderReach.groupsOf(folder), byName);
    }

    /**
     * @return whether the folder's last whole repair had every entry name every group the folder has now, so a
     *         program holding any one of them reaches all of it where the area hands those names on
     */
    public static boolean namesEveryGroup(@NonNull Row folder) {
        Tally tally = lastOf(folder);
        return tally != null && tally.top() == null && DONE.equals(tally.state())
            && tally.every().containsAll(FolderReach.groupsOf(folder));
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
            Tally tally = last != null && last.goesOn(top, close) ? last.in(RUNNING) : Tally.start(top, close);
            boolean resumed = last != null && last.goesOn(top, close);
            while (true) {
                if (progress.stopRequested()) {
                    store(folderId, tally.in(STOPPED), true);
                    throw Violations.ofForm(words("sf_repair_stopped").withArg("place", place(folder, top))
                        .withArg("walked", tally.walked()).withArg("entries", tally.entries()));
                }
                AccessWalk walk;
                try {
                    walk = place.operations().walkAccess(place.path(), true, close, top, tally.cursor(),
                        AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS, null);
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
                    Microcopy done = said(folder, tally, false);
                    return resumed ? CmsMicrocopy.sentences(List.of(words("sf_repair_went_on")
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
     */
    public record Kept(@NonNull Instant since, @Nullable String cursor, @Nullable Instant walking, long changing,
                       @Nullable Instant rightAt, long right, @Nullable String said) {

        @NonNull String json() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("since", this.since.toString());
            map.put("cursor", this.cursor);
            map.put("walking", this.walking == null ? null : this.walking.toString());
            map.put("changing", this.changing);
            map.put("right_at", this.rightAt == null ? null : this.rightAt.toString());
            map.put("right", this.right);
            map.put("said", this.said);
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
                    instant(map.get("right_at")), Tally.number(map.get("right")), Tally.text(map.get("said")));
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
     * Walks every folder of a server's own storage that keeps its own access ({@link #keep}), skipping a server set
     * apart or whose shell is not its own machine, as the drives' checks do.
     *
     * @return the folders walked
     */
    public static int keepAll() {
        int walked = 0;
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache().all()) {
            if (Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS)) || RemoteFolders.isRemote(folder)) {
                continue;
            }
            Row server = SharedFolders.serverOf(folder);
            if (server == null || server.get(HostModel.QUARANTINED_AT) != null || !HostReadings.measurable(server)) {
                continue;
            }
            keep(folder);
            walked++;
        }
        return walked;
    }

    /**
     * Puts right what changed in the folder since its last walk ended: the walk of a repair judging only entries whose
     * ctime is from then on, closing to others as the folder's last repair did (never for one never repaired so), for
     * at most {@link #KEEP_FOR}, going on at its next call where it stopped. A repair of the folder running now leaves
     * it as it stands.
     *
     * @return how the folder keeps its access now
     */
    public static @NonNull Kept keep(@NonNull Row folder) {
        int folderId = folder.get(SharedFolderModel.ID);
        Kept kept = keptOf(folder);
        Tally repaired = lastOf(folder);
        boolean close = repaired != null && repaired.closes();
        if (kept == null) {
            // Its first walk judges what changed since it was made: what was there before is Repair access's.
            Instant made = folder.get(SharedFolderModel.CREATED_AT);
            kept = new Kept(made == null ? Now.instant() : made, null, null, 0, null, 0, null);
        }
        if (!REPAIRING.add(folderId)) {
            return kept;
        }
        try {
            Instant started = kept.walking() != null ? kept.walking() : Now.instant();
            String cursor = kept.cursor();
            long changing = kept.walking() != null ? kept.changing() : 0;
            Instant until = Now.instant().plus(KEEP_FOR);
            while (true) {
                AccessWalk walk;
                try {
                    Place place = placeOf(folder);
                    walk = place.operations().walkAccess(place.path(), true, close, null, cursor,
                        AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS, kept.since());
                } catch (RuntimeException unanswered) {
                    // No answer is no walk: what this call did is not known; the next keeping walks from here again.
                    return keepStored(folderId, new Kept(kept.since(), cursor, started, changing, kept.rightAt(),
                        kept.right(), Objects.toString(unanswered.getMessage(), unanswered.toString())));
                }
                changing += walk.entries();
                if (walk.refusal() != null) {
                    return keepStored(folderId, new Kept(kept.since(), walk.next() != null ? walk.next() : cursor,
                        started, changing, kept.rightAt(), kept.right(), walk.refusal()));
                }
                cursor = walk.next();
                if (cursor == null) {
                    boolean changed = changing > 0;
                    return keepStored(folderId, new Kept(started, null, null, 0,
                        changed ? Now.instant() : kept.rightAt(), changed ? changing : kept.right(), null));
                }
                if (!Now.instant().isBefore(until)) {
                    return keepStored(folderId, new Kept(kept.since(), cursor, started, changing, kept.rightAt(),
                        kept.right(), null));
                }
            }
        } finally {
            REPAIRING.remove(folderId);
        }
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
        boolean whole = repaired != null && repaired.top() == null && DONE.equals(repaired.state());
        boolean asTheyWere = area != null && area.kind().adoptsFiles();
        Microcopy inherits = words(asTheyWere && !whole ? "sf_kept_inherits_walked" : "sf_kept_inherits");
        Kept kept = keptOf(folder);
        Microcopy keeps;
        if (Boolean.FALSE.equals(folder.get(SharedFolderModel.KEEPS_ACCESS))) {
            return CmsMicrocopy.sentences(List.of(inherits, words("sf_kept_off")));
        } else if (kept != null && kept.said() != null) {
            keeps = words("sf_kept_refused").withArg("reason", kept.said());
        } else if (kept != null && kept.rightAt() != null) {
            keeps = words("sf_kept_at").withArg("at", kept.rightAt()).withArg("entries", kept.right());
        } else {
            keeps = words("sf_kept_never");
        }
        // What turns up open to anyone is closed by the keeping only of a folder whose last repair closed so.
        return CmsMicrocopy.sentences(repaired != null && repaired.closes()
            ? List.of(inherits, keeps, words("sf_kept_closes")) : List.of(inherits, keeps));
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
        return CmsMicrocopy.sentences(said);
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
