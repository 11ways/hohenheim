package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * What the copies releases took of apps' folders hold beside those folders, counted once a day onto each copy's
 * record, and said of an app and of a server's storage areas.
 *
 * AIDEV-NOTE: two numbers per folder copy, as neither says it alone. {@link #OWN}: the bytes no other subvolume shares,
 * the filesystem's own count; five copies that share tens of GB each say little. {@link #APART}: the bytes of files it
 * holds and no LATER copy of that folder does ({@link VolumeOperations#copiesApart}), so what several older copies hold
 * together is the sum of theirs. A copy without the second counts with the first, and the sum is then said as "at
 * least"; one with neither is not known, never zero.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CopiesRoom {

    static final String OWN = "own";
    static final String APART = "apart";

    private CopiesRoom() {
    }

    /**
     * What some folder copies hold together.
     *
     * @param bytes what is known of it, null where nothing is
     * @param whole whether that is all of it; otherwise they hold at least that much
     */
    record Held(@Nullable Long bytes, boolean whole) {

        static @NonNull Held of(@NonNull Collection<Map<String, Object>> copies, boolean together) {
            Long bytes = null;
            boolean whole = true;
            for (Map<String, Object> copy : copies) {
                Object apart = copy.get(APART);
                Object counted = together && apart instanceof Number ? apart : copy.get(OWN);
                whole &= counted instanceof Number && (!together || apart instanceof Number);
                if (counted instanceof Number known) {
                    bytes = (bytes == null ? 0 : bytes) + known.longValue();
                }
            }
            return new Held(bytes, whole);
        }

        /** @return how its bytes are said: {@code whole}, {@code least} or {@code unknown} */
        @NonNull String how() {
            return this.bytes == null ? "unknown" : this.whole ? "whole" : "least";
        }

        @NonNull Microcopy into(@NonNull Microcopy words, @NonNull String bytes, @NonNull String how) {
            return words.withArg(how, this.how()).withArg(bytes, this.bytes == null ? 0L : this.bytes);
        }
    }

    /** @return an app's recorded release copies, newest first */
    static @NonNull List<Row> of(int owner) {
        return Models.get(InstanceSnapshotModel.class).find().noCache()
            .where(InstanceSnapshotModel.INSTANCE_ID.eq(owner))
            .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
            .where(InstanceSnapshotModel.STATUS.eq(InstanceSnapshotModel.STATUS_COMPLETE))
            .where(InstanceSnapshotModel.CREATED_AT.isNotNull())
            .orderBy(InstanceSnapshotModel.CREATED_AT, SortOrder.DESC)
            .orderBy(InstanceSnapshotModel.ID, SortOrder.DESC).all();
    }

    /** @return when a copy was taken */
    static @NonNull Instant takenAt(@NonNull Row copy) {
        return Objects.requireNonNull((Instant) copy.get(InstanceSnapshotModel.CREATED_AT));
    }

    /**
     * Counts onto each recorded copy of an app what it holds apart from its folders now: each folder copy's own bytes
     * (their sum the copy's {@link InstanceSnapshotModel#TOTAL_BYTES}, none where one is not known), and what it holds
     * that no later copy of that folder does.
     *
     * AIDEV-NOTE: copies that still hold a folder split off into a volume of its own are never compared: that volume
     * shares the files with them, so what they hold alone would be said far too large.
     */
    static void count(int owner) {
        List<Row> copies = of(owner).reversed();
        Set<Integer> splitOff = new HashSet<>();
        for (Row volume : InstanceVolumes.declaredFor(owner)) {
            SplitCopies left = copies.isEmpty() ? null : SplitCopies.of(volume);
            if (left != null) {
                left.copies().forEach(copy -> splitOff.add(copy.get(InstanceSnapshotModel.ID)));
            }
        }
        List<Map<String, Map<String, Object>>> inventories = new ArrayList<>();
        Map<String, List<Map<String, Object>>> byFolder = new LinkedHashMap<>();
        for (Row copy : copies) {
            Map<String, Map<String, Object>> inventory = new LinkedHashMap<>();
            InstanceSnapshots.inventoryOf(copy).forEach((name, stored) -> {
                Map<String, Object> entry = new LinkedHashMap<>(stored);
                inventory.put(name, entry);
                entry.remove(APART);
                entry.remove(OWN);
                if (entry.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String path
                        && entry.get(InstanceSnapshots.HOST_SERVER) instanceof String server) {
                    VolumeOperations.CopyRoom room = InstanceVolumes.copyRoom(server, path);
                    if (room != null) {
                        entry.put(OWN, room.exclusive());
                    }
                    if (!splitOff.contains((Integer) copy.get(InstanceSnapshotModel.ID))) {
                        // Copies of one folder on one area lie side by side; one moved to another area starts anew.
                        byFolder.computeIfAbsent(server + "\n" + name + "\n" + path.substring(0, path.lastIndexOf('/')),
                            ignored -> new ArrayList<>()).add(entry);
                    }
                }
            });
            inventories.add(inventory);
        }
        for (List<Map<String, Object>> folder : byFolder.values()) {
            List<Long> apart = folder.size() < 2 ? null : InstanceVolumes.copiesApart(
                String.valueOf(folder.getFirst().get(InstanceSnapshots.HOST_SERVER)),
                folder.stream().map(entry -> String.valueOf(entry.get(InstanceSnapshots.HOST_SNAPSHOT))).toList());
            for (int at = 0; apart != null && at < apart.size(); at++) {
                folder.get(at).put(APART, apart.get(at));
            }
        }
        for (int at = 0; at < copies.size(); at++) {
            Held own = Held.of(inventories.get(at).values(), false);
            Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.ID.eq(copies.get(at).get(InstanceSnapshotModel.ID)))
                .assign(InstanceSnapshotModel.TOTAL_BYTES, own.whole() ? own.bytes() : null)
                .assign(InstanceSnapshotModel.VOLUMES, inventories.get(at)).updateAll();
        }
    }

    /**
     * @param copies an app's copies, newest first, at least one
     * @return what they held at the last daily count: the older ones together, and what only the newest holds
     */
    static @NonNull Microcopy words(@NonNull List<Row> copies) {
        Held newest = Held.of(InstanceSnapshots.inventoryOf(copies.getFirst()).values(), false);
        List<Map<String, Object>> entries = new ArrayList<>();
        copies.subList(1, copies.size()).forEach(copy -> entries.addAll(InstanceSnapshots.inventoryOf(copy).values()));
        Held older = Held.of(entries, true);
        if (newest.bytes() == null && older.bytes() == null) {
            return HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_room_unknown");
        }
        Microcopy newestWords = newest.into(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_room_newest"),
            "room", "how");
        return copies.size() == 1 ? newestWords : Microcopy.sentences(List.of(
            older.into(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_room_older"), "room", "how")
                .withArg("count", copies.size() - 1), newestWords));
    }

    /**
     * What an app's Backups tab says of its release copies: how many, until when at most, what they hold and that the
     * older ones may go sooner.
     *
     * @return null for an app that has none
     */
    public static @Nullable Microcopy pageWords(int owner) {
        List<Row> copies = of(owner);
        if (copies.isEmpty()) {
            return null;
        }
        List<Microcopy> said = new ArrayList<>();
        said.add(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_page").withArg("count", copies.size())
            .withArg("until", takenAt(copies.getFirst()).plus(ReleaseCopies.keptFor())));
        said.add(words(copies));
        if (copies.size() > 1) {
            said.add(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("release_copies_page_sooner"));
        }
        return Microcopy.sentences(said);
    }

    /** @return per server key, a line per storage area of it that holds release copies ({@link #onServer}) */
    public static @NonNull Map<String, List<RecordReadLines.Line>> serverLines(@NonNull Collection<String> keys,
                                                                               @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        List<Integer> ids = keys.stream().map(RawValues::parsedInt).filter(Objects::nonNull).toList();
        if (!ids.isEmpty()) {
            onServers(Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()).forEach((server, mounts) ->
                lines.put(String.valueOf(server), mounts.entrySet().stream().map(on -> new RecordReadLines.Line(
                    "copies before releases on " + on.getKey(), access.text(on.getValue()))).toList()));
        }
        return lines;
    }

    /** What the copies of apps' folders hold on one storage area, as they are gathered. */
    private static final class OnArea {
        private final List<Map<String, Object>> older = new ArrayList<>();
        private final List<Map<String, Object>> newest = new ArrayList<>();
        private @Nullable Instant last;

        private @NonNull Microcopy words() {
            Held older = Held.of(this.older, true);
            Held newest = Held.of(this.newest, false);
            Long bytes = older.bytes() == null ? newest.bytes() : newest.bytes() == null ? older.bytes()
                : Long.valueOf(older.bytes() + newest.bytes());
            return new Held(bytes, older.whole() && newest.whole())
                .into(HohenheimMicrocopy.STORAGE_AREA.of("release_copies"), "room", "how")
                .withArg("until", Objects.requireNonNull(this.last).plus(ReleaseCopies.keptFor()));
        }
    }

    /**
     * @return per mount point of a server's storage areas that hold release copies, what those hold there and until
     *         when at most
     */
    public static @NonNull Map<String, Microcopy> onServer(@NonNull Row server) {
        return onServers(List.of(server)).getOrDefault((Integer) server.get(HostModel.ID), Map.of());
    }

    /** @return {@link #onServer} per id of each of these servers that holds some; the copies are read once for all */
    private static @NonNull Map<Integer, Map<String, Microcopy>> onServers(@NonNull Collection<Row> servers) {
        Map<String, Row> byName = new HashMap<>();
        servers.forEach(server -> byName.put(server.get(HostModel.NAME), server));
        Map<Integer, Map<String, OnArea>> areas = new LinkedHashMap<>();
        Map<String, Function<String, StorageAreas.Area>> places = new HashMap<>();
        Set<Integer> seen = new HashSet<>();
        for (Row copy : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.BEFORE_RELEASE.eq(true))
                .where(InstanceSnapshotModel.STATUS.eq(InstanceSnapshotModel.STATUS_COMPLETE))
                .where(InstanceSnapshotModel.CREATED_AT.isNotNull())
                .orderBy(InstanceSnapshotModel.CREATED_AT, SortOrder.DESC)
                .orderBy(InstanceSnapshotModel.ID, SortOrder.DESC).all()) {
            boolean newest = seen.add(copy.get(InstanceSnapshotModel.INSTANCE_ID));
            for (Map<String, Object> entry : InstanceSnapshots.inventoryOf(copy).values()) {
                Row server = entry.get(InstanceSnapshots.HOST_SERVER) instanceof String name ? byName.get(name) : null;
                if (server == null || !(entry.get(InstanceSnapshots.HOST_SNAPSHOT) instanceof String path)) {
                    continue;
                }
                String mount = places.computeIfAbsent(server.get(HostModel.NAME), name ->
                    InstanceVolumes.areasOfCopies(server)).apply(path).mount();
                OnArea on = areas.computeIfAbsent(server.get(HostModel.ID), id -> new LinkedHashMap<>())
                    .computeIfAbsent(mount, each -> new OnArea());
                (newest ? on.newest : on.older).add(entry);
                on.last = on.last == null ? takenAt(copy) : on.last;
            }
        }
        Map<Integer, Map<String, Microcopy>> words = new LinkedHashMap<>();
        areas.forEach((server, mounts) -> {
            Map<String, Microcopy> said = new LinkedHashMap<>();
            mounts.forEach((mount, on) -> said.put(mount, on.words()));
            words.put(server, said);
        });
        return words;
    }
}
