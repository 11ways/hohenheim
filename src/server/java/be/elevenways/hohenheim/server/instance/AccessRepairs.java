package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.AccessWalk;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Repair access of a shared folder (design D2, brief RA1): its preview, which counts what would change and changes
 * nothing, and its repair, a run of helper calls walking the folder in turn, each tallied on the folder's row, so its
 * read and page say when it last ran and what it changed, and an interrupted one goes on where it stopped.
 *
 * AIDEV-NOTE: what an entry is given is the helper's alone (volume-repair, AccessWalk): the folder's group, or on a
 * pool of drives as they are each top folder's own when it is one of the folder's, the rights volume-share gives a new
 * folder, owners and other's rights never changed. This class only walks it in calls of at most
 * {@link AccessWalk#CALL_ENTRIES} entries and {@link AccessWalk#CALL_SECONDS} seconds and keeps the tally.
 *
 * AIDEV-NOTE: going on is by the helper's cursor, a path in the walk's sorted order: what was renamed behind it while
 * the repair ran is met by the next repair, which changes only what is still wrong (a repair run twice changes nothing
 * the second time).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AccessRepairs {

    /** How long a preview walks before it says what it saw of a folder too large to see whole in one call. */
    static final Duration PREVIEW_FOR = Duration.ofSeconds(45);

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
     * @param state   done, stopped, failed or running
     * @param cursor  where it goes on; null once done
     * @param said    the helper's words for a failure, null for none
     * @param started when it started
     */
    public record Tally(@Nullable String top, @NonNull String state, @Nullable String cursor, long walked,
                        long entries, long groups, long modes, long acls, long world, long links, long other,
                        long elsewhere, int drives, @NonNull Map<String, Integer> tops,
                        @NonNull Map<String, Integer> foreign, @NonNull List<AccessWalk.Sample> samples,
                        boolean absent, @Nullable String said, @NonNull Instant started) {

        static @NonNull Tally start(@Nullable String top) {
            return new Tally(top, RUNNING, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, Map.of(), Map.of(), List.of(), false,
                null, Now.instant());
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
            String state = walk.refusal() != null ? FAILED : walk.next() == null ? DONE : RUNNING;
            return new Tally(this.top, state, walk.refusal() != null ? this.cursorAfter(walk) : walk.next(),
                this.walked + walk.walked(), this.entries + walk.entries(), this.groups + walk.groups(),
                this.modes + walk.modes(), this.acls + walk.acls(), this.world + walk.world(),
                this.links + walk.links(), this.other + walk.other(), this.elsewhere + walk.elsewhere(),
                Math.max(this.drives, walk.drives()), walkedTops, left, List.copyOf(examples),
                this.absent || walk.absent(), walk.refusal(), this.started);
        }

        /** @return where a call that failed after a part of its walk leaves it: its cursor, else where it began */
        private @Nullable String cursorAfter(@NonNull AccessWalk walk) {
            return walk.next() != null ? walk.next() : this.cursor;
        }

        @NonNull Tally in(@NonNull String newState) {
            return new Tally(this.top, newState, this.cursor, this.walked, this.entries, this.groups, this.modes,
                this.acls, this.world, this.links, this.other, this.elsewhere, this.drives, this.tops, this.foreign,
                this.samples, this.absent, this.said, this.started);
        }

        /** @return whether a repair of the same top folder goes on from this one rather than starting again */
        boolean goesOn(@Nullable String asked) {
            return !DONE.equals(this.state) && this.cursor != null && Objects.equals(this.top, asked);
        }

        @NonNull String json() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("top", this.top);
            map.put("state", this.state);
            map.put("cursor", this.cursor);
            map.put("walked", this.walked);
            map.put("entries", this.entries);
            map.put("groups", this.groups);
            map.put("modes", this.modes);
            map.put("acls", this.acls);
            map.put("world", this.world);
            map.put("links", this.links);
            map.put("other", this.other);
            map.put("elsewhere", this.elsewhere);
            map.put("drives", this.drives);
            map.put("tops", this.tops);
            map.put("foreign", this.foreign);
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
                return new Tally(text(map.get("top")), Objects.requireNonNull(text(map.get("state"))),
                    text(map.get("cursor")), number(map.get("walked")), number(map.get("entries")),
                    number(map.get("groups")), number(map.get("modes")), number(map.get("acls")),
                    number(map.get("world")), number(map.get("links")), number(map.get("other")),
                    number(map.get("elsewhere")), (int) number(map.get("drives")), groups(map.get("tops")),
                    groups(map.get("foreign")), List.of(), Boolean.TRUE.equals(map.get("absent")),
                    text(map.get("said")), Instant.parse(Objects.requireNonNull(text(map.get("started")))));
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
     * another for at most {@link #PREVIEW_FOR}, what was not reached by then said so.
     *
     * @throws Violations for a folder on another machine, or one whose server's helper refused, in words
     */
    public static @NonNull Microcopy preview(@NonNull Row folder, @Nullable String asked) {
        String top = topOf(asked);
        Instant until = Now.instant().plus(PREVIEW_FOR);
        Place place = placeOf(folder);
        Tally tally = Tally.start(top);
        do {
            AccessWalk walk = place.operations().walkAccess(place.path(), false, top, tally.cursor(),
                AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS);
            tally = tally.plus(walk);
            if (walk.refusal() != null) {
                throw Violations.ofForm(words("sf_repair_preview_refused").withArg("place", place(folder, top))
                    .withArg("reason", walk.refusal()));
            }
        } while (tally.cursor() != null && Now.instant().isBefore(until));
        return said(folder, tally, true);
    }

    /**
     * Repairs the folder's access, or its one top folder's, in calls, each tallied on the folder's row; goes on where
     * the last repair of the same top folder stopped, if it did not end.
     *
     * @return what it changed, in words
     * @throws Violations when it was stopped, a call failed (a drive away, the helper refused) or another repair of the
     *                    folder runs, in words naming how far it got
     */
    public static @NonNull Microcopy repair(@NonNull Row folder, @Nullable String asked, @NonNull Progress progress) {
        String top = topOf(asked);
        int folderId = folder.get(SharedFolderModel.ID);
        Place place = placeOf(folder);
        if (!REPAIRING.add(folderId)) {
            throw Violations.ofForm(words("sf_repair_busy").withArg("folder", nameOf(folder)));
        }
        try {
            Tally last = lastOf(folder);
            Tally tally = last != null && last.goesOn(top) ? last.in(RUNNING) : Tally.start(top);
            boolean resumed = last != null && last.goesOn(top);
            while (true) {
                if (progress.stopRequested()) {
                    store(folderId, tally.in(STOPPED), true);
                    throw Violations.ofForm(words("sf_repair_stopped").withArg("place", place(folder, top))
                        .withArg("walked", tally.walked()).withArg("entries", tally.entries()));
                }
                AccessWalk walk;
                try {
                    walk = place.operations().walkAccess(place.path(), true, top, tally.cursor(),
                        AccessWalk.CALL_ENTRIES, AccessWalk.CALL_SECONDS);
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
        tally.foreign().forEach((name, group) -> said.add(words("sf_repair_foreign").withArg("name", name)
            .withArg("group", String.valueOf(group))));
        said.add(words("sf_repair_kept").withArg("world", tally.world()).withArg("links", tally.links())
            .withArg("other", tally.other()).withArg("elsewhere", tally.elsewhere()));
        for (AccessWalk.Sample sample : tally.samples()) {
            said.add(words(sample.acl() ? "sf_repair_example_acl" : "sf_repair_example")
                .withArg("path", sample.path().isEmpty() ? nameOf(folder) : sample.path())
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
