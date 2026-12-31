package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.FolderMoveModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.host.pool.DiskPoolType;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.i18n.PlantedNames;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.LocaleContext;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * THE storage areas of a server: its first area (the volume root, as the server row says it) and every area
 * registered beside it ({@link StorageAreaModel}), where a folder lives, which one a new folder is placed on, and how
 * an area is registered, renamed and given up.
 *
 * AIDEV-NOTE: a folder's area is read off its row ({@code area_id}); an id of no area of the server the folder is on
 * now (a host move carried it) reads as that server's area of the same carried name ({@link #carriedName}), else as its
 * FIRST area, which is where the move's restore put it, so a path is never derived from another server's area. The
 * move pins the row to that area once the app is handed over (InstanceVolumes.pinAreas).
 *
 * AIDEV-NOTE: a read never writes. A server's first area is made with the server (HostModel's create hook, which
 * every lane that saves a server runs; M018 and M020 for the servers stored without it); a read of a server without
 * one fails closed instead of making it (a write on a read made a shared-kind change a linked master then synced
 * while a page was counting its reads).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StorageAreas {

    /** A root an area may have: a plain absolute path, no {@code .} or {@code ..} component, no trailing slash. */
    private static final Pattern PLAIN_ROOT = Pattern.compile("(/[A-Za-z0-9_][A-Za-z0-9_.@+-]{0,127}){1,16}");

    /** The language an area's name is carried in to another server ({@link #carriedName}). */
    private static final LocaleChain CARRIED = LocaleChain.ofTags("en");

    private StorageAreas() {
    }

    /**
     * One storage area of a server.
     *
     * @param id       the area's row
     * @param name     its name, a planted default read in the reader's language until someone renames it
     * @param root     its mount point
     * @param kind     its detected kind
     * @param detail   what its probe read
     * @param probedAt when its probe last ran, null never
     * @param first    whether it is the server's first area, its volume root
     * @param drive    the one drive of the area's pool this stands for, null for the area itself
     */
    public record Area(int id, @NonNull Microcopy name, @NonNull String root, @NonNull VolumeBackend kind,
                       @NonNull String detail, @Nullable Instant probedAt, boolean first, @Nullable Drive drive) {

        /** @return the area as every sentence names it: its name, its mount point the quiet second fact */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.STORAGE_AREA.of("area_named").withArg("name", this.name)
                .withArg("root", this.drive == null ? this.root : this.drive.pool());
        }

        /** @return where its file system is mounted: its root, or for one drive the drive's own mount point */
        public @NonNull String mount() {
            return this.drive == null ? this.root : this.drive.mount();
        }
    }

    /**
     * One drive of a pool of drives as they are, on which a folder stands whole, beside the join.
     *
     * AIDEV-NOTE: what the join cannot do (a snapshot, one drive's own room) the drive's own Btrfs can. The folders
     * lie below {@link PrivilegedHelper#PLACES_FOLDER}, beside the pool's shared folders, so neither those nor an app
     * that mounts one show them. A folder's row keeps the pool as its area and the drive beside it, so the area counts
     * it in use.
     *
     * @param memberId   the drive's row in the pool
     * @param mount      where it is mounted
     * @param filesystem its file system's UUID
     * @param pool       where the pool is mounted
     */
    public record Drive(int memberId, @NonNull String mount, @NonNull String filesystem, @NonNull String pool) {
    }

    /**
     * Where a new folder goes.
     *
     * @param area      the area
     * @param satisfied whether it offers what the folder asks; when no area of the server does, the first area is taken
     *                  as before areas existed
     */
    public record Placed(@NonNull Area area, boolean satisfied) {
    }

    /**
     * The server's first area: its volume root, of the kind its last probe found.
     *
     * @throws IllegalStateException for a server that has none, which only a writer bypassing the server's model
     *                               leaves (the model's create hook and M018 make one for every server)
     */
    public static @NonNull Area first(@NonNull Row server) {
        Integer hostId = server.get(HostModel.ID);
        Row row = hostId == null ? null : Models.get(StorageAreaModel.class).firstOf(hostId);
        if (row == null) {
            throw new IllegalStateException("Server " + server.get(HostModel.NAME) + " has no first storage area:"
                + " it was stored past its model, whose save makes one");
        }
        return areaOf(row);
    }

    /** @return the server's areas: the first, then the registered ones in the order they were registered */
    public static @NonNull List<Area> of(@NonNull Row server) {
        List<Area> areas = new ArrayList<>();
        for (Row row : Models.get(StorageAreaModel.class).findByHostId(server.get(HostModel.ID))) {
            areas.add(areaOf(row));
        }
        if (areas.isEmpty() || !areas.getFirst().first()) {
            first(server);
        }
        return areas;
    }

    /** @return every server's areas by server id, read in one query: the first, then the registered ones in order */
    public static @NonNull Map<Integer, List<Area>> ofAll() {
        return grouped(Models.get(StorageAreaModel.class).find().all());
    }

    /** @return these servers' areas by server id, read in one query: the first, then the registered ones in order */
    public static @NonNull Map<Integer, List<Area>> ofServers(@NonNull Collection<Integer> serverIds) {
        return serverIds.isEmpty() ? Map.of() : grouped(Models.get(StorageAreaModel.class).find()
            .where(StorageAreaModel.HOST_ID.in(List.copyOf(serverIds))).all());
    }

    /** @return the area rows by their server's id, each server's first area first, then in the order registered */
    private static @NonNull Map<Integer, List<Area>> grouped(@NonNull List<Row> rows) {
        Map<Integer, List<Area>> areas = new LinkedHashMap<>();
        for (Row row : rows) {
            areas.computeIfAbsent(row.get(StorageAreaModel.HOST_ID), id -> new ArrayList<>()).add(areaOf(row));
        }
        for (List<Area> each : areas.values()) {
            each.sort(Comparator.comparing((Area area) -> !area.first()).thenComparingInt(Area::id));
        }
        return areas;
    }

    /**
     * AIDEV-NOTE: the first area's mount point is the {@code storage.volume_root} setting (its home: the installer
     * confines the helper to it and the probe probes it); its row's root is the probe's evidence of it, so a folder's
     * path never follows a stale copy.
     */
    private static @NonNull Area areaOf(@NonNull Row row) {
        String detail = row.get(StorageAreaModel.KIND_DETAIL);
        boolean first = Boolean.TRUE.equals(row.get(StorageAreaModel.VOLUME_ROOT));
        String root = first ? VolumeBackends.volumeRoot() : row.get(StorageAreaModel.ROOT);
        return new Area(row.get(StorageAreaModel.ID), StorageAreaModel.nameOf(row), Objects.requireNonNull(root),
            VolumeBackend.resolve(row.get(StorageAreaModel.KIND)), detail == null ? "" : detail,
            row.get(StorageAreaModel.PROBED_AT), first, null);
    }

    /** @return the area as one drive of its pool keeps a folder whole */
    private static @NonNull Area onDrive(@NonNull Area area, @NonNull Row pool, @NonNull Row member) {
        String filesystem = member.get(DiskPoolMemberModel.FS_UUID);
        String mount = DiskPools.memberMountOf(pool.get(DiskPoolModel.NAME), filesystem);
        return new Area(area.id(), area.name(), placesOn(mount),
            VolumeBackend.resolve(BtrfsVolumeKind.ID.toString()), area.detail(), area.probedAt(), false,
            new Drive(member.get(DiskPoolMemberModel.ID), mount, filesystem, pool.get(DiskPoolModel.MOUNT_POINT)));
    }

    private static @NonNull String placesOn(@NonNull String mount) {
        return mount + "/" + PrivilegedHelper.PLACES_FOLDER;
    }

    /**
     * @return the area as each drive in its pool keeps folders whole, in the pool's order, whether the drive is there
     *         now or not; empty for an area that is no pool of drives as they are
     */
    public static @NonNull List<Area> drivesOf(@NonNull Row server, @NonNull Area area) {
        List<Area> drives = new ArrayList<>();
        if (!area.kind().keepsFoldersOnOneDrive()) {
            return drives;
        }
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            if (!area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                continue;
            }
            for (Row member : Models.get(DiskPoolMemberModel.class).findByPoolId(pool.get(DiskPoolModel.ID))) {
                if (DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))) {
                    drives.add(onDrive(area, pool, member));
                }
            }
        }
        return drives;
    }

    /**
     * Stores what a probe found at the server's volume root on its first area.
     *
     * @param space the root's size and free bytes, null where they were not measured
     */
    public static void storeFirst(@NonNull Row server, VolumeBackends.@NonNull Detection detection,
                                  @Nullable DiskSpace space) {
        StorageAreaModel model = Models.get(StorageAreaModel.class);
        first(server);
        Row row = Objects.requireNonNull(model.firstOf(server.get(HostModel.ID)));
        row.set(StorageAreaModel.ROOT, VolumeBackends.volumeRoot());
        stamp(row, detection, space);
        model.save(row);
    }

    /**
     * @return the area a folder lives on, on the server it is on now: the area its row names; for a row naming an area
     *         of another server (its app moved servers), this server's area of that area's carried name, else its
     *         first area; for a row naming none (its area went), the first area
     */
    public static @NonNull Area ofVolume(@NonNull Row volume, @NonNull Row server) {
        Integer areaId = volume.get(InstanceVolumeModel.AREA_ID);
        if (areaId == null) {
            return first(server);
        }
        Row row = Models.get(StorageAreaModel.class).findById(areaId);
        if (row == null) {
            return first(server);
        }
        if (!Objects.equals(row.get(StorageAreaModel.HOST_ID), server.get(HostModel.ID))) {
            // The first area stands for the first, whatever either is called: each server's volume root.
            Area named = Boolean.TRUE.equals(row.get(StorageAreaModel.VOLUME_ROOT)) ? null
                : carriedNamed(server, carriedName(areaOf(row)));
            return named == null ? first(server) : named;
        }
        Integer memberId = volume.get(InstanceVolumeModel.POOL_MEMBER_ID);
        if (memberId == null) {
            return areaOf(row);
        }
        Row member = Models.get(DiskPoolMemberModel.class).findById(memberId);
        Row pool = member == null ? null
            : Models.get(DiskPoolModel.class).findById(member.get(DiskPoolMemberModel.POOL_ID));
        if (pool == null) {
            // Never the join instead: the folder's path would name another place than the one that holds it.
            throw new IllegalStateException("The folder " + volume.get(InstanceVolumeModel.NAME) + " of app "
                + volume.get(InstanceVolumeModel.INSTANCE_ID) + " stands on a drive of a pool no record knows");
        }
        return onDrive(areaOf(row), pool, member);
    }

    /**
     * The name an area is carried under to another server, by a move or a backup's manifest: its name as read in
     * English, so an untyped (planted) name is the same on every server, a typed one as typed.
     *
     * AIDEV-NOTE: localized content: a planted name reads alike in every language, so one language suffices to match
     * it; a typed name is stored text. Two areas match when these names are equal, case and surrounding space aside.
     */
    public static @NonNull String carriedName(@NonNull Area area) {
        return PlantedNames.text(area.name(), CARRIED, null).trim();
    }

    /** @return the server's one area of that carried name ({@link #carriedName}), null for none or several */
    public static @Nullable Area carriedNamed(@NonNull Row server, @Nullable String carried) {
        if (carried == null || carried.isBlank()) {
            return null;
        }
        List<Area> named = of(server).stream().filter(area -> sameName(carriedName(area), carried)).toList();
        return named.size() == 1 ? named.getFirst() : null;
    }

    /** @return the server's area of that row, null for one that went or is another server's */
    public static @Nullable Area byId(@NonNull Row server, int areaId) {
        Row row = Models.get(StorageAreaModel.class).findById(areaId);
        return row == null || !Objects.equals(row.get(StorageAreaModel.HOST_ID), server.get(HostModel.ID)) ? null
            : areaOf(row);
    }


    /** @return the operations of one area of a server */
    public static @NonNull VolumeOperations operations(@NonNull Row server, @NonNull Area area) {
        return new GuardedVolumeOperations(unjudged(server, area), new GuardedVolumeOperations.Judge() {
            @Override
            public void require(boolean making) {
                AreaData.requireData(server, area, making);
            }

            @Override
            public boolean there() {
                return AreaData.there(server, area);
            }
        });
    }

    /** {@link #operations} without the question whether the area's data is there, for who asks it (AreaData). */
    public static @NonNull VolumeOperations unjudged(@NonNull Row server, @NonNull Area area) {
        return VolumeOperations.HOSTS.require().forArea(server, area.root(), area.kind(), area.first());
    }

    /**
     * @param wanted an area as a caller names it: its name as the caller reads it, or its mount point
     * @return the server's area of that name or mount point
     * @throws Violations {@code storage_area_unknown} naming what was asked and the server's areas
     */
    public static @NonNull Area named(@NonNull Row server, @NonNull String wanted) {
        String asked = wanted.trim();
        String root = PosixPaths.trimmed(asked);
        LocaleContext reader = PlantedNames.caller();
        List<Area> areas = of(server);
        for (Area area : areas) {
            if (area.root().equals(root)) {
                return area;
            }
        }
        List<Area> byName = areas.stream()
            .filter(area -> sameName(PlantedNames.text(area.name(), reader), asked)).toList();
        if (byName.size() == 1) {
            return byName.getFirst();
        }
        if (byName.size() > 1) {
            // A default name reads as another language's typed one: the mount point tells them apart.
            List<Microcopy> alike = new ArrayList<>();
            byName.forEach(area -> alike.add(area.words()));
            throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_ambiguous")
                .withArg("wanted", wanted).withArg("areas", Microcopy.list(alike)));
        }
        List<Microcopy> known = new ArrayList<>();
        areas.forEach(area -> known.add(area.words()));
        throw Violations.ofField("area", wanted, HohenheimMicrocopy.VIOLATIONS.of("storage_area_unknown")
            .withArg("wanted", wanted).withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("areas", Microcopy.list(known)));
    }

    /** @return whether two names are one, case and surrounding space aside */
    private static boolean sameName(@NonNull String first, @NonNull String second) {
        return first.trim().toLowerCase(Locale.ROOT).equals(second.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * @return the name as it is stored, trimmed
     * @throws Violations {@code storage_area_name_missing}, {@code storage_area_name_too_long}, or
     *                    {@code storage_area_name_taken} when another area of the server is called so as the writer
     *                    reads it
     */
    private static @NonNull String requireName(@NonNull Row server, @Nullable String name, int except) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("storage_area_name_missing"));
        }
        if (trimmed.length() > StorageAreaModel.NAME_MAX) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("storage_area_name_too_long")
                .withArg("max", StorageAreaModel.NAME_MAX));
        }
        LocaleContext writer = PlantedNames.caller();
        for (Area area : of(server)) {
            if (area.id() != except && sameName(PlantedNames.text(area.name(), writer), trimmed)) {
                throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("storage_area_name_taken")
                    .withArg("name", trimmed).withArg("area", area.words())
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
        return trimmed;
    }

    /**
     * THE placement of a new folder: beside the owner's other folders when their area offers what the owner's kind
     * asks, else the first area offering it, in order (so folders declared together, as a database server's are, land
     * on one area); when none does, beside them, else the first area that keeps folders with a size limit (the first
     * area as before areas existed, whenever it can), which the folder's read then says.
     *
     * AIDEV-NOTE: a sibling on an area that lacks the need never pulls a new folder after it (rehearsal R18B P8: an
     * app's new folder followed its sibling onto an area without snapshots, then its read advised moving it).
     *
     * @param siblings the areas the owner's other folders live on
     */
    public static @NonNull Placed place(@NonNull Row server, @NonNull StorageNeed need,
                                        @NonNull Collection<Area> siblings) {
        for (Area sibling : siblings) {
            if (need.satisfiedBy(sibling.kind())) {
                return new Placed(sibling, true);
            }
        }
        List<Area> areas = of(server);
        for (Area area : areas) {
            if (area.kind().supportsQuota() && need.satisfiedBy(area.kind())) {
                return new Placed(area, true);
            }
        }
        // None offers it: beside the owner's other folders, else the first area that keeps folders (the first area as
        // before areas existed, when it can).
        if (!siblings.isEmpty()) {
            return new Placed(siblings.iterator().next(), false);
        }
        for (Area area : areas) {
            if (area.kind().supportsQuota()) {
                return new Placed(area, false);
            }
        }
        return new Placed(areas.getFirst(), false);
    }

    /** @return whether an area of the server offers what is asked */
    public static boolean offered(@NonNull Row server, @NonNull StorageNeed need) {
        for (Area area : of(server)) {
            if (area.kind().supportsQuota() && need.satisfiedBy(area.kind())) {
                return true;
            }
        }
        return false;
    }

    /**
     * What a folder's read says of where it lives: its area and kind, and, when the area lacks what its owner's kind
     * asks, whether another area of the server offers it.
     */
    public static @NonNull Microcopy words(@NonNull Area area, @NonNull Row server, @NonNull StorageNeed need) {
        Microcopy on = onWords(area);
        if (need.satisfiedBy(area.kind())) {
            return on;
        }
        return HohenheimMicrocopy.STORAGE_AREA.of(offered(server, need) ? "lacks_need_elsewhere" : "lacks_need_nowhere")
            .withArg("where", on).withArg("need", need.words());
    }

    /** @return where a folder lives as its read says it: its area and kind, nothing asked of them */
    public static @NonNull Microcopy onWords(@NonNull Area area) {
        return HohenheimMicrocopy.STORAGE_AREA.of("on_area").withArg("area", area.words())
            .withArg("kind", area.kind().label());
    }

    /** @return every root a folder may live under, on any server: what the container funnel's containment accepts */
    public static @NonNull List<String> allRoots() {
        List<String> roots = new ArrayList<>();
        roots.add(VolumeBackends.volumeRoot());
        try {
            for (Row row : Models.get(StorageAreaModel.class).find().all()) {
                String root = row.get(StorageAreaModel.ROOT);
                if (root != null && !roots.contains(root)) {
                    roots.add(root);
                }
            }
            for (Row pool : Models.get(DiskPoolModel.class).find().all()) {
                for (Row member : Models.get(DiskPoolMemberModel.class).findByPoolId(pool.get(DiskPoolModel.ID))) {
                    roots.add(placesOn(DiskPools.memberMountOf(pool.get(DiskPoolModel.NAME),
                        member.get(DiskPoolMemberModel.FS_UUID))));
                }
            }
        } catch (RuntimeException unreadable) {
            // No datasource in scope: the volume root alone, which is what every folder had before areas.
            Blast.log("VOLUMES: could not read the storage areas -", unreadable.getMessage());
        }
        return roots;
    }

    /**
     * @return the roots of a server's areas beside its first that its helper confines verbs to: its installer's
     *         {@code --area} roots, each of a kind that is one ({@link VolumeBackend#installerArea}); a pool of drives
     *         as they are is reached through the pool's own mounts and never named
     */
    public static @NonNull List<String> registeredRoots(@NonNull Row server) {
        List<String> roots = new ArrayList<>();
        for (Area area : of(server)) {
            if (!area.first() && area.kind().installerArea()) {
                roots.add(area.root());
            }
        }
        return roots;
    }

    /**
     * @param machine a machine as {@link HostShell#machine} names it, "" for the controller's own
     * @return the roots of every area of every record of that machine, each once: what a root controller judges an
     *         area's root by where the machine's helper judges it by its own ({@link QuotaCount#script})
     */
    public static @NonNull List<String> rootsOnMachine(@NonNull String machine) {
        List<String> roots = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().noCache().all()) {
            String reached = HostShell.machineOf(server);
            if (!machine.equals(reached == null ? "" : reached)) {
                continue;
            }
            for (Area area : of(server)) {
                if (!roots.contains(area.root())) {
                    roots.add(area.root());
                }
            }
        }
        return roots;
    }

    /**
     * @return the lowest privileged helper version that does every verb this controller calls of the server: the
     *         one-area need, the areas' helper where folders may live beside the first area, each area kind's own,
     *         and every disk pool arm where the server holds a pool or a drive root allowed one
     */
    public static int helperNeeded(@NonNull Row server) {
        int needed = PrivilegedHelper.needed();
        for (Area area : of(server)) {
            if (!area.first()) {
                needed = Math.max(needed, PrivilegedHelper.AREAS_SINCE);
            }
            if (area.kind() instanceof VolumeBackendKind kind) {
                needed = Math.max(needed, kind.helperSince());
            }
            if (area.kind().keepsFoldersOnOneDrive() && (area.root().equals(server.get(HostModel.BACKUPS_AREA))
                    || Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.AREA_ID.eq(area.id()))
                        .where(InstanceVolumeModel.POOL_MEMBER_ID.isNotNull()).count() > 0)) {
                needed = Math.max(needed, PrivilegedHelper.DRIVE_PLACES_SINCE);
            }
        }
        // AIDEV-NOTE: the pool arms are optional to every other server, so a helper without them read "does all this
        // Hohenheim asks" on a server with pool drives (Starfleet, 2026-12-05); here they count where pools may be,
        // each pool by what its own type asks (a pool of drives as they are read so beside helper 36, Gobelijn
        // 2026-12-16); a pool of a type this build does not know needs the newest.
        int id = server.get(HostModel.ID);
        if (Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(id))
                .where(HostDriveModel.POOL_ALLOWED.eq(true)).first() != null) {
            needed = Math.max(needed, PrivilegedHelper.poolNeeded());
        }
        for (Row pool : Models.get(DiskPoolModel.class).find().where(DiskPoolModel.SERVER_ID.eq(id)).all()) {
            DiskPoolType type = DiskPoolTypes.of(pool);
            needed = Math.max(needed, type == null ? PrivilegedHelper.VERSION : type.helperNeeded());
        }
        return needed;
    }

    /**
     * Registers an existing mount point of a server as a storage area under a name, its kind detected there.
     *
     * @param shell the server's shell, as its operation's handler took it ({@link HostShell#forHost})
     * @return the area
     * @throws Violations naming why, before anything is stored: a name that is missing, too long or another area's,
     *                    a root that is no plain absolute path, one that lies in or over another area, one that is no
     *                    mount point or whose kind cannot hold a folder with a size limit, or a privileged helper that
     *                    cannot keep folders there yet (with its command)
     */
    public static @NonNull Area register(@NonNull Row server, @Nullable String name, @NonNull String root,
                                         @NonNull HostShell shell) {
        String named = requireName(server, name, -1);
        String wanted = PosixPaths.trimmed(root);
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        if ("/".equals(wanted)) {
            // The server's own root is a plain path; it is refused for what it is, never called malformed (R18B P6).
            throw Violations.ofField("root", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_root_system")
                .withArg("server", serverName));
        }
        if (!PLAIN_ROOT.matcher(wanted).matches() || wanted.contains("/.")) {
            throw Violations.ofField("root", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_root_invalid")
                .withArg("root", root));
        }
        for (Area area : of(server)) {
            if (overlaps(area.root(), wanted)) {
                throw Violations.ofField("root", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_overlaps")
                    .withArg("root", wanted).withArg("other", area.words()).withArg("server", serverName));
            }
        }
        VolumeBackends.Detection detection = VolumeBackends.probeRoot(shell, wanted, true);
        if (!detection.backend().supportsQuota() && !(detection.backend().isImplemented()
                && detection.backend().sharedFoldersOnly())) {
            // A filesystem no kind recognises has no kind to name: its own type is in the detail (R18 D5, "it is None").
            Microcopy unusable = detection.backend() == VolumeBackend.NONE
                ? HohenheimMicrocopy.VIOLATIONS.of("storage_area_unrecognised")
                : HohenheimMicrocopy.VIOLATIONS.of("storage_area_unusable").withArg("kind", detection.backend().label());
            throw Violations.ofField("root", root, unusable.withArg("root", wanted).withArg("server", serverName)
                .withArg("detail", detection.detail()));
        }
        requireHelperKeeps(server, shell, named, wanted);
        StorageAreaModel model = Models.get(StorageAreaModel.class);
        Row row = model.createEmptyRow();
        row.set(StorageAreaModel.HOST_ID, server.get(HostModel.ID));
        row.set(StorageAreaModel.NAME, named);
        row.set(StorageAreaModel.ROOT, wanted);
        row.set(StorageAreaModel.VOLUME_ROOT, false);
        stamp(row, detection, VolumeOperations.forBackend(detection.backend(), shell).space(wanted));
        model.save(row);
        return areaOf(row);
    }

    /**
     * Registers, as a server is admitted, every root its helper keeps folders on that no area of the server holds yet,
     * as {@code server_area_set} registers one ({@link #register}): named after its mount point's last folder (the
     * whole mount point where another area is called so), its kind detected there, and said in the server's activity
     * with whether new database servers go there now. Never throws: a server whose helper or daemon does not answer
     * adopts nothing, and its admission stands.
     *
     * AIDEV-NOTE: {@code install-host.sh --area} confines the helper to an area and registers nothing, so a fresh
     * server's areas waited for an operator to name each one again by hand (found 2026-12-07). Adopted ONCE, at
     * admission (HostAdmission.admit), never on a later check, a boot, a deploy or a read: an admitted server adopts
     * nothing after a deploy, and an area an operator gave up never comes back. The admission runs as the check_host
     * operation, which holds the server's subject lease (CmsCommands.EXTERNAL), the very lease server_area_set
     * registers under, so two admissions never register one root twice; the installer's offline --check-local-host
     * runs before the server serves anything.
     *
     * @return the areas registered now
     */
    public static @NonNull List<Area> adoptAtAdmission(@NonNull Row server) {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            HostShell shell = HostShell.forHost(server);
            PrivilegedHelper.Standing standing = PrivilegedHelper.standing(shell);
            if (standing != null && !standing.level(PrivilegedHelper.AREAS_SINCE)) {
                return List.of();
            }
            List<String> roots = PrivilegedHelper.roots(shell);
            if (roots == null) {
                Blast.log("STORAGE AREAS: the helper of", serverName, "did not say which areas it keeps folders on");
                return List.of();
            }
            List<String> pools = HostModel.isIncus(server) ? IncusPools.paths(IncusClients.forHost(server)) : List.of();
            return adoptConfined(server, shell, roots, pools);
        } catch (IOException | RuntimeException unasked) {
            // Nothing is adopted from a question that was not answered; the admission itself already stands.
            Blast.log("STORAGE AREAS: no area of", serverName, "adopted at its admission -", unasked.getMessage());
            return List.of();
        }
    }

    /**
     * {@link #adoptAtAdmission} for the roots its helper answered. Never taken: the helper's first root (the server's
     * first area), a root lying in, over or at a registered area, a disk pool's mount ({@link DiskPools#MOUNTS}), and
     * one that is, holds or lies in an Incus pool's mount or source; each is logged, as is one that cannot be
     * registered (no mount point, a kind without size limits).
     *
     * @param roots what the helper said it keeps folders on ({@link PrivilegedHelper#roots}), its first area's first
     * @param pools where the server's Incus pools keep their data ({@link IncusPools#paths})
     */
    private static @NonNull List<Area> adoptConfined(@NonNull Row server, @NonNull HostShell shell,
                                                     @NonNull List<String> roots, @NonNull List<String> pools) {
        List<Area> adopted = new ArrayList<>();
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        for (String root : roots.subList(Math.min(1, roots.size()), roots.size())) {
            String held = of(server).stream().filter(area -> overlaps(area.root(), root)).map(Area::root).findFirst()
                .map(other -> "the registered area at " + other)
                .or(() -> overlaps(DiskPools.MOUNTS, root) ? Optional.of("the disk pools' mounts") : Optional.empty())
                .or(() -> pools.stream().filter(pool -> overlaps(pool, root)).findFirst()
                    .map(pool -> "the Incus pool data at " + pool))
                .orElse(null);
            if (held != null) {
                Blast.log("STORAGE AREAS: the helper of", serverName, "keeps folders on", root,
                    "which is not adopted: it is, holds or lies in", held);
                continue;
            }
            String last = root.substring(root.lastIndexOf('/') + 1);
            Area area;
            try {
                area = registerAdopted(server, last.isEmpty() ? root : last, root, shell);
            } catch (Violations refused) {
                Blast.log("STORAGE AREAS: the helper of", serverName, "keeps folders on", root,
                    "which could not be registered -", refused.getMessage());
                continue;
            }
            Placed databases = place(server, StorageNeed.FAST_WRITES, List.of());
            History.event(Models.get(HostModel.class), server.get(HostModel.ID), Change.fact(
                HohenheimActivityAction.STORAGE_AREA_ADOPTED, Map.of(HohenheimActivityAction.NAME_KEY,
                    PlantedNames.text(area.name(), PlantedNames.caller()), HohenheimActivityAction.PATH_KEY, root,
                    HohenheimActivityAction.DATABASES_KEY, databases.satisfied() && databases.area().id() == area.id())));
            adopted.add(area);
        }
        return adopted;
    }

    /** {@link #register} under {@code name}, else under the mount point itself where another area is called so. */
    private static @NonNull Area registerAdopted(@NonNull Row server, @NonNull String name, @NonNull String root,
                                                @NonNull HostShell shell) {
        try {
            return register(server, name, root, shell);
        } catch (Violations refused) {
            if (name.equals(root) || !"storage_area_name_taken".equals(refused.all().getFirst().message().key())) {
                throw refused;
            }
            return register(server, root, root, shell);
        }
    }

    /**
     * Gives an area of a server, the first one included, another name; a first area renamed to its default as the
     * writer reads it keeps reading in every reader's language.
     *
     * @param wanted the area, by its name or mount point
     * @return the area as it is called now
     * @throws Violations {@code storage_area_unknown}, or a name that is missing, too long or another area's
     */
    public static @NonNull Area rename(@NonNull Row server, @NonNull String wanted, @Nullable String name) {
        Area area = named(server, wanted);
        String named = requireName(server, name, area.id());
        StorageAreaModel model = Models.get(StorageAreaModel.class);
        Row row = Objects.requireNonNull(model.findById(area.id()));
        row.set(StorageAreaModel.NAME, StorageAreaModel.PLANTING.typed(named, row.get(StorageAreaModel.PLANTING_KEY),
            row.get(StorageAreaModel.NAME), PlantedNames.caller()));
        model.save(row);
        return areaOf(row);
    }

    /**
     * Gives up a registered area that holds no folder; its mount point and its files stay as they are.
     *
     * @throws Violations {@code storage_area_first} for the first area, {@code storage_area_in_use} naming how many
     *                    folders live there
     * @return the area given up
     */
    public static @NonNull Area unregister(@NonNull Row server, @NonNull String root) {
        Area area = requireUnused(server, root);
        Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.AREA_ID.eq(area.id()))
            .assign(InstanceVolumeModel.AREA_ID, null).assign(InstanceVolumeModel.POOL_MEMBER_ID, null)
            .bypassBehaviours().updateAll();
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id())).delete();
        if (Objects.equals(server.get(HostModel.ID), HostModel.localHostId())) {
            DatabaseBackups.areaGivenUp(Path.of(area.root()));
        }
        return area;
    }

    /**
     * Judges whether a registered area may be given up, changing nothing: what {@link #unregister} refuses, refused.
     *
     * @throws Violations as {@link #unregister} does
     * @return the area
     */
    public static @NonNull Area requireUnused(@NonNull Row server, @NonNull String root) {
        return requireUnused(server, root, false);
    }

    /**
     * {@link #requireUnused(Row, String)}, its shared folders left out when they go with the area (a pool of drives
     * as they are, whose folders hold the drives' own files: their uses are the caller's to refuse).
     *
     * @throws Violations as {@link #unregister} does
     * @return the area
     */
    public static @NonNull Area requireUnused(@NonNull Row server, @NonNull String root, boolean foldersGoWithIt) {
        Area area = named(server, root);
        if (area.first()) {
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_first")
                .withArg("area", area.words()));
        }
        // A folder whose app moved to another server since names this area no more (ofVolume): its stale id goes, and
        // only the folders of apps on this server keep the area in use.
        List<Row> naming = Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.AREA_ID.eq(area.id())).all();
        List<Integer> owners = new ArrayList<>();
        for (Row volume : naming) {
            owners.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
        }
        List<String> holders = new ArrayList<>();
        List<Integer> here = new ArrayList<>();
        if (!owners.isEmpty()) {
            for (Row owner : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(owners))
                    .where(InstanceModel.onServer(server.get(HostModel.ID))).all()) {
                here.add(owner.get(InstanceModel.ID));
                holders.add(String.valueOf((Object) owner.get(InstanceModel.NAME)));
            }
        }
        long folders = naming.stream().filter(volume -> here.contains(volume.get(InstanceVolumeModel.INSTANCE_ID)))
            .count();
        if (folders > 0) {
            // The folders are named by whose they are (an app's or a database server's), never all called "folders
            // of apps" (rehearsal R18B P6).
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_in_use")
                .withArg("area", area.words()).withArg("count", folders).withArg("owners", String.join(", ", holders)));
        }
        List<String> shared = foldersGoWithIt ? List.of() : SharedFolders.onArea(server, area);
        if (!shared.isEmpty()) {
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_shared_folders")
                .withArg("area", area.words()).withArg("count", shared.size())
                .withArg("folders", String.join(", ", shared)));
        }
        // A storage keeping its backups on the area (AreaStorages: read off its folder) goes with neither a give-up nor
        // a take-apart: its backups would be left where no storage reaches them.
        List<String> storages = AreaStorages.keptOn(server, area);
        if (!storages.isEmpty()) {
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_backups")
                .withArg("area", area.words()).withArg("count", storages.size())
                .withArg("storages", String.join(", ", storages)));
        }
        // Folders the trash keeps (an app in the trash, the engine of a database kept with one) name the area too: their
        // delete for good frees it, never a cleared area that loses where their data is.
        List<String> kept = new ArrayList<>();
        if (!owners.isEmpty()) {
            List<Row> trashed = Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                .where(InstanceModel.ID.in(owners))
                .where(InstanceModel.onServer(server.get(HostModel.ID))).all();
            Set<Integer> keptEngines = DatabaseInstances.keptAmong(trashed);
            for (Row owner : trashed) {
                if (owner.get(InstanceModel.GENERATED_BY) == null) {
                    kept.add(String.valueOf((Object) owner.get(InstanceModel.NAME)));
                } else if (keptEngines.contains((Integer) owner.get(InstanceModel.ID))) {
                    Row database = StoredRows.byId(Models.get(DatabaseModel.class),
                        (Integer) owner.get(InstanceModel.GENERATED_FOR_ID));
                    kept.add(String.valueOf((Object) Objects.requireNonNull(database).get(DatabaseModel.NAME)));
                }
            }
        }
        if (!kept.isEmpty()) {
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_keeps_trash")
                .withArg("area", area.words()).withArg("kept", String.join(", ", kept)));
        }
        int moving = Models.get(FolderMoveModel.class).find().where(Criteria.or(
            FolderMoveModel.FROM_AREA_ID.eq(area.id()), FolderMoveModel.TO_AREA_ID.eq(area.id()))).all().size();
        if (moving > 0) {
            // A move in flight (or one a restart has yet to settle) copies to or from it.
            throw Violations.ofField("area", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_moving")
                .withArg("area", area.words()));
        }
        return area;
    }

    /**
     * Probes every registered area of a server again and stores what it found; never throws, an area its server did
     * not answer for keeps its last finding.
     */
    public static void refresh(@NonNull Row server) {
        Integer id = server.get(HostModel.ID);
        if (id == null) {
            return;
        }
        StorageAreaModel model = Models.get(StorageAreaModel.class);
        for (Row row : model.findByHostId(id)) {
            if (Boolean.TRUE.equals(row.get(StorageAreaModel.VOLUME_ROOT))) {
                // The volume root is probed and stored by the preflight itself (VolumeBackends.store).
                continue;
            }
            try {
                HostShell shell = HostShell.forHost(server);
                String root = row.get(StorageAreaModel.ROOT);
                VolumeBackends.Detection detection = VolumeBackends.probeRoot(shell, root, true);
                stamp(row, detection, VolumeOperations.forBackend(detection.backend(), shell).space(root));
                model.save(row);
            } catch (RuntimeException unprobed) {
                Blast.log("VOLUMES: could not probe the storage area", row.get(StorageAreaModel.ROOT), "-",
                    unprobed.getMessage());
            }
        }
    }

    /**
     * Asks every area of every server that is not quarantined whose kind keeps a count it can lose to be counted again
     * where it is not ({@link VolumeOperations#countAgain}), as the five-minute sweep runs it: an area that reads
     * counted is asked and nothing is started there.
     *
     * @return how many areas were asked
     */
    public static int countAgain() {
        Map<Integer, List<Area>> areas = ofAll();
        if (areas.isEmpty()) {
            return 0;
        }
        int asked = 0;
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(List.copyOf(areas.keySet())))
                .all()) {
            if (server.get(HostModel.QUARANTINED_AT) != null) {
                continue;
            }
            for (Area area : areas.getOrDefault(server.get(HostModel.ID), List.of())) {
                if (!(area.kind() instanceof VolumeBackendKind kind) || !kind.recounts()) {
                    continue;
                }
                try {
                    operations(server, area).countAgain(area.root());
                    asked++;
                } catch (RuntimeException unasked) {
                    Blast.log("VOLUMES: the storage area", area.root(), "could not be asked to be counted again -",
                        unasked.getMessage());
                }
            }
        }
        return asked;
    }

    private static void stamp(@NonNull Row row, VolumeBackends.@NonNull Detection detection,
                              @Nullable DiskSpace space) {
        row.set(StorageAreaModel.KIND, detection.backend().token());
        row.set(StorageAreaModel.KIND_DETAIL, detection.detail());
        row.set(StorageAreaModel.SIZE_BYTES, space == null ? null : space.totalBytes());
        row.set(StorageAreaModel.FREE_BYTES, space == null ? null : space.freeBytes());
        row.set(StorageAreaModel.PROBED_AT, Now.instant());
    }

    /**
     * Refuses, on a server whose controller is no root shell, an area its privileged helper cannot keep folders on:
     * none installed, one sudo does not run, one older than {@link PrivilegedHelper#AREAS_SINCE}, or one not installed
     * with this root among its areas; the refusal says which.
     *
     * @throws Violations {@code storage_area_helper} naming why and the command that brings the helper level
     */
    private static void requireHelperKeeps(@NonNull Row server, @NonNull HostShell shell, @NonNull String name,
                                           @NonNull String root) {
        if (shell.elevated()) {
            return;
        }
        PrivilegedHelper.Standing standing;
        try {
            standing = PrivilegedHelper.standing(shell);
        } catch (IllegalStateException unanswered) {
            standing = null;
        }
        String why;
        if (standing == null) {
            why = "helper_unanswered";
        } else if (standing.installed() <= 0) {
            why = "helper_missing";
        } else if (!standing.granted()) {
            why = "helper_ungranted";
        } else if (standing.installed() < PrivilegedHelper.AREAS_SINCE) {
            why = "helper_older";
        } else {
            List<String> roots = PrivilegedHelper.roots(shell);
            if (roots != null && roots.contains(root)) {
                return;
            }
            why = "helper_without_area";
        }
        List<String> areas = new ArrayList<>(registeredRoots(server));
        areas.add(root);
        throw Violations.ofField("root", root, HohenheimMicrocopy.VIOLATIONS.of("storage_area_helper")
            .withArg("area", HohenheimMicrocopy.STORAGE_AREA.of("area_named").withArg("name", Microcopy.literal(name))
                .withArg("root", root))
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("cause", HohenheimMicrocopy.STORAGE_AREA.of(why))
            .withArg("command", PrivilegedHelper.levelCommand(PrivilegedHelper.runningJar(),
                VolumeBackends.volumeRoot(), areas, HostModel.hasSshLane(server)
                    ? server.get(HostModel.SSH_TARGET) : null)));
    }

    /** @return whether one root lies in, over or at the other */
    private static boolean overlaps(@NonNull String first, @NonNull String second) {
        return first.equals(second) || first.startsWith(second + "/") || second.startsWith(first + "/");
    }

    /** The name of a server read's lines saying its storage areas. */
    public static final String READ_LINE = "storage area ";

    /**
     * What a server's read says of its storage areas, one line each: its root, kind, what it offers and its free room,
     * measured as it is read (a {@code df}, never a walk of its folders).
     *
     * @return per server key its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            List<RecordReadLines.Line> said = new ArrayList<>();
            for (Area area : of(server)) {
                said.add(new RecordReadLines.Line(READ_LINE + area.root(), access.text(areaWords(server, area))));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    /**
     * @return one area as a read says it, its room measured now: what a read and a register's answer both say, so a
     *     just-registered area never reads "free room not measured" (rehearsal R18B P6)
     */
    public static @NonNull Microcopy areaWords(@NonNull Row server, @NonNull Area area) {
        return areaWords(area, spaceOf(server, area));
    }

    /** @return an area's room measured now, one drive's where it stands for one; null where it could not be measured */
    public static @Nullable DiskSpace spaceOf(@NonNull Row server, @NonNull Area area) {
        try {
            return operations(server, area).space(area.mount());
        } catch (RuntimeException unmeasured) {
            return null;
        }
    }

    /** @return an area's room as every read says it, or that it was not measured */
    public static @NonNull Microcopy roomWords(@Nullable DiskSpace space) {
        return space == null ? HohenheimMicrocopy.STORAGE_AREA.of("room_unknown")
            : HohenheimMicrocopy.STORAGE_AREA.of("room").withArg("free", space.freeBytes())
                .withArg("size", space.totalBytes());
    }

    /** @return one area as a read says it: its name, kind, whether it is the first, what it offers and its room */
    public static @NonNull Microcopy areaWords(@NonNull Area area, @Nullable DiskSpace space) {
        List<Microcopy> offers = new ArrayList<>();
        if (area.kind().supportsQuota()) {
            offers.add(HohenheimMicrocopy.STORAGE_AREA.of("offers_size_limit"));
        }
        if (area.kind().supportsSnapshot()) {
            offers.add(HohenheimMicrocopy.STORAGE_AREA.of("offers_snapshots"));
        }
        if (area.kind().sharedFoldersOnly()) {
            offers.add(HohenheimMicrocopy.STORAGE_AREA.of("offers_shared_folders_only"));
        }
        if (area.kind().keepsFoldersOnOneDrive()) {
            offers.add(HohenheimMicrocopy.STORAGE_AREA.of("offers_backup_places"));
        }
        if (area.kind().fastSynchronousWrites()) {
            offers.add(HohenheimMicrocopy.STORAGE_AREA.of("offers_fast_writes"));
        }
        Microcopy offered = offers.isEmpty() ? HohenheimMicrocopy.STORAGE_AREA.of("offers_nothing")
            : Microcopy.list(offers);
        Microcopy room = roomWords(space);
        return HohenheimMicrocopy.STORAGE_AREA.of(area.first() ? "read_first" : "read_area")
            .withArg("name", area.name()).withArg("kind", area.kind().label()).withArg("offers", offered)
            .withArg("room", room);
    }
}
