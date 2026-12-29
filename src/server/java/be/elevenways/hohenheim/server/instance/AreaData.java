package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.RootFacts;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether the data of a storage area is there: the file system at its root is the one its folders were made on. An app
 * whose folders lie on an area that shows another one waits, in words, and starts once its data is back.
 *
 * AIDEV-NOTE: found 2026-12-29 on Robbedoes: its volume root is an image file mounted with nofail, so nothing waits for
 * it at a boot, and Docker makes a missing bind folder anew on the disk beneath: a database would have started empty.
 * "A folder is there" is no evidence (the empty mount point is one too), so the area keeps the identity of its file
 * system and mount point (RootFacts.identity), and only that identity is the data.
 *
 * AIDEV-NOTE: an area made before identities were kept has none. It is recorded only while the folders its apps use are
 * all seen in it (judge); until then an app is held when its own folder is established gone, or all of the area's
 * are. A folder that could not be looked into (an older helper, closed to this controller) is neither seen nor gone: it
 * holds no app, and the area's data stays not known by anything. While something is held, the identity is recorded only
 * with no folder gone, so an app that found its folder on the wrong disk never names that disk the data. A place of a
 * disk pool is judged by its mount point here, as the pool knows its own drives (DiskPools.placeAway).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AreaData {

    /** The folders last said to be closed to this controller, by area. */
    private static final Map<Integer, Set<String>> UNSEEN = new ConcurrentHashMap<>();

    private AreaData() {
    }

    /** Whether an area's data is there. */
    private enum Footing { THERE, AWAY, UNKNOWN }

    private record Judged(@NonNull Footing footing) {

        private static final Judged THERE = new Judged(Footing.THERE);
        private static final Judged AWAY = new Judged(Footing.AWAY);
        private static final Judged UNKNOWN = new Judged(Footing.UNKNOWN);

        boolean there() {
            return this.footing == Footing.THERE;
        }

        /** @return why it is not known to be there, for one that is not; for a start with what happens next */
        @NonNull Microcopy why(StorageAreas.@NonNull Area area, boolean starting) {
            return HohenheimMicrocopy.STORAGE_AREA.of(this.footing != Footing.AWAY ? "data_unknown"
                : starting ? "data_away" : "data_elsewhere").withArg("root", area.root());
        }
    }

    /** What an area shows, beside the folders known to have been made on it. */
    private record Shown(@Nullable RootFacts facts, @Nullable String identity, @NonNull Set<String> made,
                         @NonNull Set<String> running) {
    }

    /**
     * Refuses the start of an app while the data of its own folders, of a shared folder it mounts or of a database
     * server it needs is not there.
     *
     * @param restoring whether the start puts its folders there itself, so an area that keeps no identity yet and shows
     *                  none of them is no reason to wait
     * @throws Violations {@code instance_place_away} naming the app, the folder or database server, and why
     */
    static void requireThere(@NonNull Row instance, @NonNull Row host, boolean restoring) {
        require(instance, host, usedBy(instance, host), restoring, "instance_place_away", true);
    }

    /**
     * Refuses to take a copy of an app's data (a backup, a snapshot, a move, a database's dump) while what is at the
     * place of its own folders, or of a shared folder it owns, is not its data; the watch takes a scheduled backup
     * missed so once the data is back.
     *
     * AIDEV-NOTE: asked before the app is held still or stopped for the copy; the copy itself is asked again by the
     * area's own operations (GuardedVolumeOperations).
     *
     * @throws Violations {@code instance_data_not_there} naming the app, the folder and why
     */
    public static void requireReadable(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Integer hostId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        Row host = hostId == null ? null : Models.get(HostModel.class).findById(hostId);
        if (instance == null || host == null) {
            return;
        }
        List<Used> read = ownOf(instance, host);
        for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(List.of(instanceId))) {
            if (!RemoteFolders.isRemote(folder)
                    && Objects.equals(folder.get(SharedFolderModel.SERVER_ID), host.get(HostModel.ID))) {
                read.add(new Used(SharedFolders.areaOf(folder, host), folder.get(SharedFolderModel.NAME), null));
            }
        }
        require(instance, host, read, false, "instance_data_not_there", false);
    }

    private static void require(@NonNull Row instance, @NonNull Row host, @NonNull List<Used> needed,
                                boolean restoring, @NonNull String refusal, boolean starting) {
        Map<Integer, Judged> judged = new LinkedHashMap<>();
        Map<Integer, Set<String>> folders = new LinkedHashMap<>();
        for (Used used : needed) {
            Set<String> paths = folders.computeIfAbsent(used.area().id(), id -> new LinkedHashSet<>());
            if (used.path() != null) {
                paths.add(used.path());
            }
        }
        for (Used used : needed) {
            Judged one = judged.computeIfAbsent(used.area().id(), id -> judge(host, used.area(), restoring, true,
                folders.get(id)));
            if (!one.there()) {
                // Before the refusal is stamped: what waits is what was refused since this moment (startWaiting).
                markAway(used.area());
                int owner = ApplicationReleases.linkOwnerOf(instance);
                Row app = Objects.requireNonNullElse(Models.get(InstanceModel.class).findById(owner), instance);
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(refusal)
                    .withArg("app", InstanceModel.nameOf(app)).withArg("folder", used.name())
                    .withArg("reason", one.why(used.area(), starting)));
            }
        }
    }

    /**
     * Refuses work on an area's folders while its data is not known to be there.
     *
     * @param making whether only new files are made there ({@link #requireThere}'s {@code restoring})
     * @throws Violations {@code area_data_not_there} naming the area and why
     */
    public static void requireData(@NonNull Row server, StorageAreas.@NonNull Area area, boolean making) {
        Judged judged = judge(server, area, making, false, Set.of());
        if (!judged.there()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("area_data_not_there")
                .withArg("area", area.words()).withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
                .withArg("reason", judged.why(area, false)));
        }
    }

    /** @return whether the area's data is known to be there now */
    public static boolean there(@NonNull Row server, StorageAreas.@NonNull Area area) {
        return judge(server, area, false, false, Set.of()).there();
    }

    /** @return the areas of the app's own folders, a release's being its app's */
    private static @NonNull List<Used> ownOf(@NonNull Row instance, @NonNull Row host) {
        List<Used> own = new ArrayList<>();
        addOwn(own, new LinkedHashSet<>(List.of(instance.get(InstanceModel.ID),
            ApplicationReleases.linkOwnerOf(instance))), host, null);
        return own;
    }

    /**
     * An area an app needs, and the name of what lies there: its folder, or a database server's.
     *
     * @param path the folder on it, null for one judged by its area alone (a shared folder)
     */
    private record Used(StorageAreas.@NonNull Area area, @NonNull String name, @Nullable String path) {
    }

    /** @return each area whose data the app needs on its server, a folder of its own before a database server's */
    private static @NonNull List<Used> usedBy(@NonNull Row instance, @NonNull Row host) {
        List<Used> used = ownOf(instance, host);
        int id = instance.get(InstanceModel.ID);
        for (Row folder : SharedFolders.localFoldersMountedBy(id)) {
            if (Objects.equals(folder.get(SharedFolderModel.SERVER_ID), host.get(HostModel.ID))) {
                used.add(new Used(SharedFolders.areaOf(folder, host), folder.get(SharedFolderModel.NAME), null));
            }
        }
        for (int engineId : StartNeeds.of(instance).engines()) {
            Row engine = Models.get(InstanceModel.class).findById(engineId);
            if (engine != null && Objects.equals(engine.get(InstanceModel.HOST_ID), host.get(HostModel.ID))) {
                addOwn(used, Set.of(engineId), host, InstanceModel.nameOf(engine));
            }
        }
        return used;
    }

    private static void addOwn(@NonNull List<Used> used, @NonNull Set<Integer> owners, @NonNull Row host,
                               @Nullable String name) {
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(List.copyOf(owners))).all()) {
            StorageAreas.Area area = StorageAreas.ofVolume(volume, host);
            used.add(new Used(area, name != null ? name : volume.get(InstanceVolumeModel.NAME),
                InstanceVolumes.pathOn(area, volume.get(InstanceVolumeModel.INSTANCE_ID),
                    volume.get(InstanceVolumeModel.NAME))));
        }
    }

    /**
     * Whether the area's data is there now; one without an identity is given it once every folder its running apps use
     * (without a running one: every folder ever filled) is seen in it.
     *
     * @param restoring whether an area without an identity that shows none of its folders is about to be given them
     * @param recording whether the identity seen is kept: a start and the watch do, a look before other work does not
     * @param needed    the folders that must not be gone while the area has no identity, null for every one ever filled
     */
    private static @NonNull Judged judge(@NonNull Row server, StorageAreas.@NonNull Area area, boolean restoring,
                                         boolean recording, @Nullable Set<String> needed) {
        Row row = Models.get(StorageAreaModel.class).findById(area.id());
        String kept = row == null ? null : row.get(StorageAreaModel.DATA_IDENTITY);
        Shown shown = shown(server, area, kept == null);
        RootFacts facts = shown.facts();
        if (facts == null) {
            return Judged.UNKNOWN;
        }
        if (DiskPools.isPlace(server, area.root())) {
            return facts.mount().equals(area.root()) ? Judged.THERE : Judged.AWAY;
        }
        if (kept != null) {
            if (shown.identity() == null) {
                return Judged.UNKNOWN;
            }
            return kept.equals(shown.identity()) ? Judged.THERE : Judged.AWAY;
        }
        if (shown.made().isEmpty()) {
            return Judged.THERE;
        }
        Set<String> gone = new HashSet<>(shown.made());
        gone.retainAll(facts.gone());
        if (!restoring && (gone.size() == shown.made().size()
                || (needed == null ? !gone.isEmpty() : !Collections.disjoint(gone, needed)))) {
            return Judged.AWAY;
        }
        Set<String> wanted = shown.running().isEmpty() ? shown.made() : shown.running();
        boolean waits = row != null && row.get(StorageAreaModel.AWAY_SINCE) != null;
        if (recording && shown.identity() != null && facts.seen().containsAll(wanted) && (!waits || gone.isEmpty())) {
            record(server, area, shown.identity());
        } else if (recording) {
            sayUnseen(server, area, shown, facts);
        }
        return Judged.THERE;
    }

    /** Logs, once per finding, which folders keep the area's data from being known, as they could not be looked into. */
    private static void sayUnseen(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull Shown shown,
                                  @NonNull RootFacts facts) {
        Set<String> unseen = new LinkedHashSet<>(shown.made());
        unseen.removeAll(facts.seen());
        unseen.removeAll(facts.gone());
        if (!unseen.isEmpty() && !unseen.equals(UNSEEN.put(area.id(), unseen))) {
            Blast.log("VOLUMES: the data at", area.root(), "of", server.get(HostModel.NAME), "is not known by anything"
                + " yet: whether these folders are there could not be looked into:", String.join(", ", unseen));
        }
    }

    private static @NonNull Shown shown(@NonNull Row server, StorageAreas.@NonNull Area area, boolean withFolders) {
        Set<String> made = new LinkedHashSet<>();
        Set<String> running = new LinkedHashSet<>();
        if (withFolders) {
            made(server, area, made, running);
        }
        RootFacts facts;
        try {
            facts = StorageAreas.unjudged(server, area).rootFacts(area.root(), made);
        } catch (RuntimeException unanswered) {
            Blast.log("VOLUMES: what is at", area.root(), "of", server.get(HostModel.NAME), "was not read -",
                unanswered.getMessage());
            facts = null;
        }
        return new Shown(facts, facts == null ? null : facts.identity(), made, running);
    }

    /** Collects the folders apps of the server had on the area once filled, and those of the apps that run. */
    private static void made(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull Set<String> made,
                             @NonNull Set<String> running) {
        Map<Integer, Row> apps = new LinkedHashMap<>();
        for (Row app : appsOn(server)) {
            apps.put(app.get(InstanceModel.ID), app);
        }
        if (apps.isEmpty()) {
            return;
        }
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(List.copyOf(apps.keySet())))
                .where(InstanceVolumeModel.FILLED_AT.isNotNull()).all()) {
            if (StorageAreas.ofVolume(volume, server).id() != area.id()) {
                continue;
            }
            int owner = volume.get(InstanceVolumeModel.INSTANCE_ID);
            String path = InstanceVolumes.pathOn(area, owner, volume.get(InstanceVolumeModel.NAME));
            made.add(path);
            if (InstanceModel.STATUS_RUNNING.equals(apps.get(owner).get(InstanceModel.STATUS))) {
                running.add(path);
            }
        }
    }

    private static @NonNull List<Row> appsOn(@NonNull Row server) {
        List<Row> apps = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(server.get(HostModel.ID))).all()) {
            if (!InstanceModel.SOFT_DELETE.isTrashed(app)) {
                apps.add(app);
            }
        }
        return apps;
    }

    /**
     * Records what the area's data is known by, unless another look recorded it meanwhile; a guest of an area mounted
     * on its own is from then on left to Hohenheim's start, which waits for it, as its daemon's own start does not.
     */
    private static void record(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull String identity) {
        int recorded = Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
            .and(StorageAreaModel.DATA_IDENTITY.isNull()).assign(StorageAreaModel.DATA_IDENTITY, identity).updateAll();
        if (recorded == 0) {
            return;
        }
        Blast.log("VOLUMES: the data at", area.root(), "of", server.get(HostModel.NAME), "is known by", identity);
        ServerStarts.applyPolicy(server.get(HostModel.ID));
    }

    /** @return whether a folder of the app lies on a file system mounted on its own, which a boot may bring late */
    static boolean mayBeAway(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Integer hostId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        Row host = hostId == null ? null : Models.get(HostModel.class).findById(hostId);
        if (instance == null || host == null) {
            return false;
        }
        for (Used used : ownOf(instance, host)) {
            Row row = Models.get(StorageAreaModel.class).findById(used.area().id());
            String kept = row == null ? null : row.get(StorageAreaModel.DATA_IDENTITY);
            // An area beside the first is a mount point of its own; the first is one when its data was seen on one.
            if (!used.area().first() || kept != null && !kept.endsWith(" /")) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the area keeps its data's identity and does not show it: what is not in it is not known gone */
    static boolean hides(@NonNull Row server, StorageAreas.@NonNull Area area) {
        Row row = Models.get(StorageAreaModel.class).findById(area.id());
        return row != null && (row.get(StorageAreaModel.DATA_IDENTITY) != null
            || DiskPools.isPlace(server, area.root())) && !there(server, area);
    }

    private static void markAway(StorageAreas.@NonNull Area area) {
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
            .and(StorageAreaModel.AWAY_SINCE.isNull()).assign(StorageAreaModel.AWAY_SINCE, Now.instant()).updateAll();
    }

    /**
     * Looks at every area of this installation's servers whose data was away, or is not known by anything yet: one
     * found back starts the apps that waited for it.
     *
     * @return how many areas were looked at
     */
    public static int watch() {
        int looked = 0;
        for (Row row : Models.get(StorageAreaModel.class).find().noCache().all()) {
            Instant awaySince = row.get(StorageAreaModel.AWAY_SINCE);
            if (awaySince == null && row.get(StorageAreaModel.DATA_IDENTITY) != null) {
                continue;
            }
            Row server = Models.get(HostModel.class).findById(row.get(StorageAreaModel.HOST_ID));
            StorageAreas.Area area = server == null || server.get(HostModel.QUARANTINED_AT) != null ? null
                : StorageAreas.byId(server, row.get(StorageAreaModel.ID));
            if (area == null || awaySince == null
                    && (DiskPools.isPlace(server, area.root()) || !holdsFolders(server, area))) {
                continue;
            }
            looked++;
            try {
                // What waited is back once none of its folders is gone, or its kept identity is shown.
                if (judge(server, area, false, true, awaySince == null ? Set.of() : null).there()
                        && awaySince != null) {
                    back(server, area, awaySince);
                }
            } catch (RuntimeException failed) {
                Blast.log("VOLUMES: the look at", area.root(), "of", server.get(HostModel.NAME), "failed -",
                    failed.getMessage());
            }
        }
        return looked;
    }

    private static boolean holdsFolders(@NonNull Row server, StorageAreas.@NonNull Area area) {
        Set<String> made = new HashSet<>();
        made(server, area, made, new HashSet<>());
        return !made.isEmpty();
    }

    /**
     * Starts what waited for the area, its own apps first, then those needing a database server among them; then takes
     * their scheduled backups that fell due while it was away and were not made.
     */
    private static void back(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull Instant awaySince) {
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
            .assign(StorageAreaModel.AWAY_SINCE, null).updateAll();
        Set<Integer> engines = new LinkedHashSet<>();
        Set<Integer> others = new LinkedHashSet<>();
        List<Row> apps = appsOn(server);
        Set<Integer> needed = new HashSet<>();
        StartNeeds.of(apps).values().forEach(needs -> needed.addAll(needs.engines()));
        for (Row app : apps) {
            if (usedBy(app, server).stream().anyMatch(used -> used.area().id() == area.id())) {
                int id = app.get(InstanceModel.ID);
                (needed.contains(id) ? engines : others).add(ApplicationReleases.linkOwnerOf(app));
            }
        }
        engines.addAll(others);
        RemoteFolders.startWaiting(engines, area.root(), server, awaySince, () -> MissedBackups.take(engines,
            awaySince));
    }

    /**
     * Takes what is at the area's root now as its data, because a person says so (a new disk its files were put on),
     * and starts what waited for it.
     *
     * @return what was taken: how many of the area's folders are in it
     * @throws Violations {@code storage_area_data_unread} where the server did not say what is there, or
     *                    {@code storage_area_data_not_there} where nothing is mounted and none of its folders is there
     */
    public static @NonNull Microcopy accept(@NonNull Row server, @NonNull String wanted) {
        StorageAreas.Area area = StorageAreas.named(server, wanted);
        Shown shown = shown(server, area, true);
        if (shown.facts() == null || shown.identity() == null) {
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_data_unread")
                .withArg("area", area.words()));
        }
        Row row = Objects.requireNonNull(Models.get(StorageAreaModel.class).findById(area.id()));
        String kept = row.get(StorageAreaModel.DATA_IDENTITY);
        // An empty disk mounted at the same place may be meant; a place nothing is mounted at any more is no data.
        if (shown.facts().seen().isEmpty() && !shown.made().isEmpty()
                && (kept == null || !kept.endsWith(" " + shown.facts().mount()))) {
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_data_not_there")
                .withArg("area", area.words()));
        }
        Instant awaySince = row.get(StorageAreaModel.AWAY_SINCE);
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
            .assign(StorageAreaModel.DATA_IDENTITY, shown.identity()).updateAll();
        ServerStarts.applyPolicy(server.get(HostModel.ID));
        if (awaySince != null) {
            back(server, area, awaySince);
        }
        return HohenheimMicrocopy.STORAGE_AREA.of("data_accepted").withArg("area", area.words())
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("seen", shown.facts().seen().size()).withArg("folders", shown.made().size());
    }
}
