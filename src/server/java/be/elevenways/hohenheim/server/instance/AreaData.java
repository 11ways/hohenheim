package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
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
import java.util.HashMap;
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
 * AIDEV-NOTE: 2026-12-30: a server recovered on a new disk (its own database put back) keeps the old disk's identity,
 * so even a restore is refused there until a person says once that the storage is new (accept, fresh). That never starts
 * an app on nothing: each app whose kept folders are not on it is marked (RestoreWaits.lose) and neither starts nor is
 * copied until they are there, so a disk that was only away loses nothing by it either.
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
        if (!restoring) {
            requireShared(instance, host);
            requireNotLost(instance, host, false);
        }
    }

    /**
     * Refuses the start of an app a shared folder of which is gone from its area: its container would be given an empty
     * one. Asked of every start, as an app may be given a folder that was gone before.
     *
     * @throws Violations {@code shared_folder_gone} naming the app and the folder
     */
    private static void requireShared(@NonNull Row instance, @NonNull Row host) {
        for (Row folder : SharedFolders.localFoldersMountedBy(instance.get(InstanceModel.ID))) {
            if (Objects.equals(folder.get(SharedFolderModel.SERVER_ID), host.get(HostModel.ID))
                    && Boolean.TRUE.equals(gone(folder, host))) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_gone")
                    .withArg("app", nameOfApp(instance)).withArg("folder", folder.get(SharedFolderModel.NAME)));
            }
        }
    }

    /** @return whether a shared folder of the server is gone from its area, null where that could not be read */
    static @Nullable Boolean gone(@NonNull Row folder, @NonNull Row server) {
        StorageAreas.Area area = SharedFolders.areaOf(folder, server);
        String path = SharedFolders.pathOn(area, folder.get(SharedFolderModel.NAME));
        RootFacts facts = read(server, area, Set.of(path));
        return facts == null || !facts.gone().contains(path) && !facts.seen().contains(path) ? null
            : facts.gone().contains(path);
    }

    /**
     * Refuses an app marked as having lost its folders with the storage they were on, until each is seen again; then
     * the mark goes.
     *
     * @param reading whether only its own folders are asked for: a copy of them needs no shared one
     * @throws Violations {@code instance_folders_lost} naming the app and the folders that are not there, {@code
     *                    database_data_lost} naming the database server or database whose engine it is, or
     *                    {@code instance_place_away} where that could not be read
     */
    private static void requireNotLost(@NonNull Row instance, @NonNull Row host, boolean reading) {
        int owner = ApplicationReleases.linkOwnerOf(instance);
        Row app = Objects.requireNonNullElse(Models.get(InstanceModel.class).findById(owner), instance);
        if (!RestoreWaits.lost(app)) {
            return;
        }
        List<String> missing = new ArrayList<>();
        boolean all = true;
        for (Kept folder : keptOn(host, appsOn(host, true).stream()
                .filter(each -> ApplicationReleases.linkOwnerOf(each) == owner).toList())) {
            if (reading && folder.shared()) {
                all = false;
                continue;
            }
            RootFacts facts = read(host, folder.area(), Set.of(folder.path()));
            if (facts != null && facts.gone().contains(folder.path())) {
                missing.add(folder.name());
            } else if (facts == null || !facts.seen().contains(folder.path())) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_place_away")
                    .withArg("app", InstanceModel.nameOf(app)).withArg("folder", folder.name())
                    .withArg("reason", Judged.UNKNOWN.why(folder.area(), true)));
            }
        }
        if (!missing.isEmpty()) {
            OwnedInstances.Known known = OwnedInstances.knownAs(app);
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(InstanceModel.MODEL_ID.equals(known.model())
                    ? "instance_folders_lost" : "database_data_lost")
                .withArg("app", known.name()).withArg("folders", String.join(", ", missing)));
        }
        if (all) {
            RestoreWaits.found(owner);
        }
    }

    /**
     * A folder that holds an app's data: one of its own that is kept and was used once, or a shared folder it uses.
     *
     * @param app     the app, an application rather than its release
     * @param running whether a workload of the app runs
     */
    private record Kept(int app, StorageAreas.@NonNull Area area, @NonNull String path, @NonNull String name,
                        boolean shared, boolean running) {
    }

    /**
     * AIDEV-NOTE: an application's releases stay on the server they ran on when the app goes to another one, and its
     * folders do not: only an app that lives on the server has data there, whatever is left of it.
     *
     * @param apps apps of the server, an application's releases beside it
     * @return every folder that holds data of one of them
     */
    private static @NonNull List<Kept> keptOn(@NonNull Row server, @NonNull List<Row> apps) {
        Map<Integer, List<Row>> workloads = new LinkedHashMap<>();
        for (Row app : apps) {
            workloads.computeIfAbsent(ApplicationReleases.linkOwnerOf(app), each -> new ArrayList<>()).add(app);
        }
        workloads.keySet().retainAll(livingOn(server, apps, workloads.keySet()));
        if (workloads.isEmpty()) {
            return List.of();
        }
        List<Integer> owners = List.copyOf(workloads.keySet());
        List<Kept> kept = new ArrayList<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(owners)).all()) {
            int owner = volume.get(InstanceVolumeModel.INSTANCE_ID);
            // One that is not kept comes back empty by its own declaration: nothing of it is lost.
            if (!Boolean.FALSE.equals(volume.get(InstanceVolumeModel.KEPT))
                    && wasUsed(volume, workloads.get(owner))) {
                StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
                if (area.drive() != null) {
                    // On one drive of a pool: judged by that drive at each use, never by the pool's area.
                    continue;
                }
                String name = volume.get(InstanceVolumeModel.NAME);
                kept.add(new Kept(owner, area, InstanceVolumes.pathOn(area, owner, name), name, false,
                    runs(workloads.get(owner))));
            }
        }
        Map<Integer, Row> folders = new HashMap<>();
        for (Row folder : Models.get(SharedFolderModel.class).find()
                .where(SharedFolderModel.SERVER_ID.eq(server.get(HostModel.ID))).all()) {
            if (!RemoteFolders.isRemote(folder)) {
                folders.put(folder.get(SharedFolderModel.ID), folder);
            }
        }
        if (folders.isEmpty()) {
            return kept;
        }
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApps(owners)) {
            Row folder = folders.get((Integer) use.get(SharedFolderUseModel.FOLDER_ID));
            if (folder != null && use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                int owner = use.get(SharedFolderUseModel.INSTANCE_ID);
                StorageAreas.Area area = SharedFolders.areaOf(folder, server);
                String name = folder.get(SharedFolderModel.NAME);
                kept.add(new Kept(owner, area, SharedFolders.pathOn(area, name), name, true,
                    runs(workloads.get(owner))));
            }
        }
        return kept;
    }

    /** @return the owners among {@code owners} whose own record is on the server; one naming none is on the local one */
    private static @NonNull Set<Integer> livingOn(@NonNull Row server, @NonNull List<Row> apps,
                                                  @NonNull Set<Integer> owners) {
        Set<Integer> living = new HashSet<>();
        apps.forEach(app -> living.add(app.get(InstanceModel.ID)));
        Set<Integer> unread = new HashSet<>(owners);
        unread.removeAll(living);
        if (!unread.isEmpty()) {
            int serverId = server.get(HostModel.ID);
            for (Row owner : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(unread)))
                    .all()) {
                if (owner.get(InstanceModel.HOST_ID) == null && serverId == HostModel.localHostId()) {
                    living.add(owner.get(InstanceModel.ID));
                }
            }
        }
        return living;
    }

    private static boolean runs(@NonNull List<Row> workloads) {
        return workloads.stream().anyMatch(each -> InstanceModel.STATUS_RUNNING.equals(each.get(InstanceModel.STATUS)));
    }

    /**
     * AIDEV-NOTE: 2026-12-30: FILLED_AT alone is no evidence that a folder was never used: only a plain container's first
     * deploy, a move and a restore stamp it, never an application's, a database server's, a workspace's or an Incus
     * guest's, so their servers knew their data by nothing and a new disk would have started their databases empty. A
     * folder is made at the latest when a workload of its app starts, and is measured only while it is there.
     */
    private static boolean wasUsed(@NonNull Row volume, @NonNull List<Row> workloads) {
        if (volume.get(InstanceVolumeModel.FILLED_AT) != null) {
            return true;
        }
        Instant made = volume.get(InstanceVolumeModel.CREATED_AT);
        boolean measured = volume.get(InstanceVolumeModel.OBSERVED_AT) != null;
        for (Row workload : workloads) {
            Instant started = workload.get(InstanceModel.STARTED_AT);
            if (started != null && (made == null || !made.isAfter(started))
                    || measured && !InstanceModel.STATUS_CREATED.equals(workload.get(InstanceModel.STATUS))) {
                return true;
            }
        }
        return false;
    }

    private static @NonNull String nameOfApp(@NonNull Row instance) {
        return InstanceModel.nameOf(Objects.requireNonNullElse(Models.get(InstanceModel.class)
            .findById(ApplicationReleases.linkOwnerOf(instance)), instance));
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
        requireNotLost(instance, host, true);
    }

    private static void require(@NonNull Row instance, @NonNull Row host, @NonNull List<Used> needed,
                                boolean restoring, @NonNull String refusal, boolean starting) {
        Map<String, Judged> judged = new LinkedHashMap<>();
        Map<String, Set<String>> folders = new LinkedHashMap<>();
        for (Used used : needed) {
            Set<String> paths = folders.computeIfAbsent(used.area().root(), root -> new LinkedHashSet<>());
            if (used.path() != null) {
                paths.add(used.path());
            }
        }
        for (Used used : needed) {
            Judged one = judged.computeIfAbsent(used.area().root(), root -> judge(host, used.area(), restoring, true,
                folders.get(root)));
            if (!one.there()) {
                // Before the refusal is stamped: what waits is what was refused since this moment (startWaiting).
                markAway(used.area());
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(refusal)
                    .withArg("app", nameOfApp(instance)).withArg("folder", used.name())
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
            if (judged.footing() == Footing.AWAY) {
                // A restore refused here is what a person sees first on a recovered server: its page offers the way on.
                markAway(area);
            }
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
        if (area.drive() != null) {
            return judgeDrive(server, area, area.drive());
        }
        Row row = Models.get(StorageAreaModel.class).findById(area.id());
        // A pool knows its own drives, so its place keeps no identity: it is there while mounted, and holds the data
        // while the folders are in it (a pool made anew at the same place holds none).
        boolean place = DiskPools.isPlace(server, area.root());
        String kept = row == null || place ? null : row.get(StorageAreaModel.DATA_IDENTITY);
        Shown shown = shown(server, area, kept == null, false);
        RootFacts facts = shown.facts();
        if (facts == null) {
            return Judged.UNKNOWN;
        }
        if (place && !facts.mount().equals(area.root())) {
            return Judged.AWAY;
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
        if (place) {
            return Judged.THERE;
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

    /** A drive is there while its own file system is mounted at its place; whether its pool is open says nothing. */
    private static @NonNull Judged judgeDrive(@NonNull Row server, StorageAreas.@NonNull Area area,
                                              StorageAreas.@NonNull Drive drive) {
        RootFacts facts = read(server, area, Set.of());
        if (facts == null) {
            return Judged.UNKNOWN;
        }
        if (!facts.mount().equals(drive.mount())) {
            return Judged.AWAY;
        }
        return facts.source().isEmpty() ? Judged.UNKNOWN
            : facts.source().equals(drive.filesystem()) ? Judged.THERE : Judged.AWAY;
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

    /** @param lostToo whether the folders of apps marked as having lost theirs count (RestoreWaits.lose) */
    private static @NonNull Shown shown(@NonNull Row server, StorageAreas.@NonNull Area area, boolean withFolders,
                                        boolean lostToo) {
        Set<String> made = new LinkedHashSet<>();
        Set<String> running = new LinkedHashSet<>();
        if (withFolders) {
            made(server, area, made, running, lostToo);
        }
        RootFacts facts = read(server, area, made);
        return new Shown(facts, facts == null ? null : facts.identity(), made, running);
    }

    /** @return what the server shows at the area's root, null where it did not answer */
    private static @Nullable RootFacts read(@NonNull Row server, StorageAreas.@NonNull Area area,
                                            @NonNull Set<String> folders) {
        try {
            return StorageAreas.unjudged(server, area).rootFacts(area.root(), folders);
        } catch (RuntimeException unanswered) {
            Blast.log("VOLUMES: what is at", area.root(), "of", server.get(HostModel.NAME), "was not read -",
                unanswered.getMessage());
            return null;
        }
    }

    /** Collects the folders on the area that hold data of the server's apps, and those of the apps that run. */
    private static void made(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull Set<String> made,
                             @NonNull Set<String> running, boolean lostToo) {
        List<Row> apps = appsOn(server, false);
        Set<Integer> lost = new HashSet<>();
        for (Row app : apps) {
            if (!lostToo && app.get(InstanceModel.RESTORE_WAITS) != null && RestoreWaits.lost(app)) {
                lost.add(app.get(InstanceModel.ID));
            }
        }
        for (Kept folder : keptOn(server, apps)) {
            if (folder.area().id() == area.id() && !lost.contains(folder.app())) {
                made.add(folder.path());
                if (folder.running()) {
                    running.add(folder.path());
                }
            }
        }
    }

    /** @param trashedToo whether apps in the trash count, which may be taken out of it again */
    private static @NonNull List<Row> appsOn(@NonNull Row server, boolean trashedToo) {
        List<Row> apps = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().noCache().withTrashed()
                .where(InstanceModel.HOST_ID.eq(server.get(HostModel.ID))).all()) {
            if (trashedToo || !InstanceModel.SOFT_DELETE.isTrashed(app)) {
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
        if (area.drive() != null) {
            return !there(server, area);
        }
        Row row = Models.get(StorageAreaModel.class).findById(area.id());
        return row != null && (row.get(StorageAreaModel.DATA_IDENTITY) != null
            || DiskPools.isPlace(server, area.root())) && !there(server, area);
    }

    private static void markAway(StorageAreas.@NonNull Area area) {
        if (area.drive() != null) {
            // The pool's own watch says since when a drive of it is away.
            return;
        }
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
        made(server, area, made, new HashSet<>(), true);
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
        List<Row> apps = appsOn(server, false);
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
     * Takes what is at the area's root now as its data, because a person says so, and starts what waited for it and has
     * its folders there; an app whose kept folders are not is marked and waits for them (RestoreWaits.lose).
     *
     * @param fresh whether the person says the storage is new and the data comes back from backups; without it, storage
     *              holding none of the area's folders is refused
     * @return what was taken: how many of the area's folders are in it, and how many apps wait for theirs
     * @throws Violations {@code storage_area_data_unread} where the server did not say what is there, or
     *                    {@code storage_area_data_not_there} where none of its folders is there and it is not said new
     */
    public static @NonNull Microcopy accept(@NonNull Row server, @NonNull String wanted, boolean fresh) {
        StorageAreas.Area area = StorageAreas.named(server, wanted);
        Shown shown = shown(server, area, true, true);
        if (shown.facts() == null || shown.identity() == null) {
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_data_unread")
                .withArg("area", area.words()));
        }
        boolean place = DiskPools.isPlace(server, area.root());
        if (place && !shown.facts().mount().equals(area.root())) {
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_pool_away")
                .withArg("area", area.words()));
        }
        Row row = Objects.requireNonNull(Models.get(StorageAreaModel.class).findById(area.id()));
        // An empty disk looks the same whether the right one is away or it is the new one: only a person knows.
        if (!fresh && shown.facts().seen().isEmpty() && !shown.made().isEmpty()) {
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_data_not_there")
                .withArg("area", area.words()));
        }
        List<Integer> returned = new ArrayList<>();
        int lost = markLost(server, area, shown.facts(), fresh, returned);
        Instant awaySince = row.get(StorageAreaModel.AWAY_SINCE);
        if (!place) {
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
                .assign(StorageAreaModel.DATA_IDENTITY, shown.identity()).updateAll();
        }
        ServerStarts.applyPolicy(server.get(HostModel.ID));
        if (awaySince != null) {
            back(server, area, awaySince);
        }
        // Refused since before this area was last away: the look above (awaySince) does not count them as waiting.
        RemoteFolders.startWaiting(returned, area.root(), server, Instant.EPOCH);
        return HohenheimMicrocopy.STORAGE_AREA.of(fresh ? "new_storage_accepted" : "data_accepted")
            .withArg("area", area.words())
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("seen", shown.facts().seen().size()).withArg("folders", shown.made().size())
            .withArg("lost", lost);
    }

    /**
     * Marks each app of the server a kept or shared folder of which is gone from what the area shows, one in the trash
     * too; on storage said to be new one that is not seen there is enough, as nothing says that it is.
     *
     * @param returned receives the apps marked before whose folders on the area are all seen
     * @return how many are marked, those in the trash not counted
     */
    private static int markLost(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull RootFacts facts,
                                boolean fresh, @NonNull List<Integer> returned) {
        List<Row> apps = appsOn(server, true);
        Map<Integer, List<Kept>> byApp = new LinkedHashMap<>();
        for (Kept folder : keptOn(server, apps)) {
            if (folder.area().id() == area.id()) {
                byApp.computeIfAbsent(folder.app(), each -> new ArrayList<>()).add(folder);
            }
        }
        int lost = 0;
        for (Row app : apps) {
            List<Kept> folders = byApp.getOrDefault((Integer) app.get(InstanceModel.ID), List.of());
            boolean own = false;
            List<String> shared = new ArrayList<>();
            for (Kept folder : folders) {
                if (fresh ? !facts.seen().contains(folder.path()) : facts.gone().contains(folder.path())) {
                    if (folder.shared()) {
                        shared.add(folder.name());
                    } else {
                        own = true;
                    }
                }
            }
            boolean trashed = InstanceModel.SOFT_DELETE.isTrashed(app);
            if (own || !shared.isEmpty()) {
                RestoreWaits.lose(app.get(InstanceModel.ID), own, shared);
                lost += trashed ? 0 : 1;
            } else if (!trashed && !folders.isEmpty() && RestoreWaits.lost(app)
                    && folders.stream().allMatch(folder -> facts.seen().contains(folder.path()))) {
                // Its start looks at every folder of it, those on other areas too, and lifts the mark (requireNotLost).
                returned.add(app.get(InstanceModel.ID));
            }
        }
        return lost;
    }

    /** @return the areas an app or a restore was refused for, by their server's id: the first of each; one query */
    public static @NonNull Map<Integer, StorageAreas.Area> refusedAreas() {
        Map<Integer, StorageAreas.Area> away = new LinkedHashMap<>();
        List<Row> rows = Models.get(StorageAreaModel.class).find().where(StorageAreaModel.AWAY_SINCE.isNotNull()).all();
        for (Row row : rows) {
            int serverId = row.get(StorageAreaModel.HOST_ID);
            Row server = Models.get(HostModel.class).findById(serverId);
            StorageAreas.Area area = server == null ? null : StorageAreas.byId(server, row.get(StorageAreaModel.ID));
            // The place of a pool that is not open has its own words and its own way back.
            if (area != null && DiskPools.placeAway(server, area.root()) == null) {
                away.putIfAbsent(serverId, area);
            }
        }
        return away;
    }
}
