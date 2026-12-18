package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The storage pools of an Incus server, READ from its daemon whenever they are asked for: their names, drivers and
 * room, the pool a guest's disks are made on, and the refusal of a guest whose pool is unknown or has no room for the
 * disks it asks.
 *
 * AIDEV-NOTE: the one reader of a daemon's pools; the host disk reading ({@link HostDisk#incusSpace}), the import's
 * judge (IncusMachineImport.judge), the device lane's new and grown data disks and the preflight's storage check
 * (IncusPreflight) read them here too. Nothing is stored, so a pool made with plain Incus tooling is there at the next
 * read. Incus pools are not storage areas (folders for app data, {@link StorageAreas}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusPools {

    /**
     * The deadline of each daemon request a read of pools makes for a page: a server that does not answer within it
     * is said as not read, and never holds up a read of several servers.
     */
    public static final long READ_TIMEOUT_MS = 3_000;

    /**
     * One pool as its daemon reports it.
     *
     * @param status its state as the daemon names it ({@code Created} once usable)
     * @param space  its size and free room, null when not read or not reported
     */
    public record Pool(@NonNull String name, @NonNull String driver, @NonNull String status,
                       @Nullable DiskSpace space) {

        /** @return whether the daemon reports it made and usable */
        public boolean created() {
            return "Created".equalsIgnoreCase(this.status);
        }
    }

    /** The pool a guest's disks land on, with its room as the daemon reports it now. */
    public record Placed(@NonNull String name, @NonNull DiskSpace space) {
    }

    private IncusPools() {
    }

    /** @return every pool of the daemon, in its order, with its driver and status; room is not read */
    public static @NonNull List<Pool> listed(@NonNull IncusClient incus) throws IOException {
        List<Pool> pools = new ArrayList<>();
        for (Map<String, Object> pool : incus.storagePools()) {
            pools.add(new Pool(Objects.toString(pool.get("name"), ""), Objects.toString(pool.get("driver"), ""),
                Objects.toString(pool.get("status"), ""), null));
        }
        return pools;
    }

    /** @return every pool of the daemon, in its order, each with its room read; a pool whose room is unread has none */
    public static @NonNull List<Pool> of(@NonNull IncusClient incus) throws IOException {
        List<Pool> pools = new ArrayList<>();
        for (Pool pool : listed(incus)) {
            DiskSpace space;
            try {
                space = space(incus, pool.name());
            } catch (IOException unmeasured) {
                Blast.log("INCUS POOLS: no room read for pool", pool.name(), "-", unmeasured.getMessage());
                space = null;
            }
            pools.add(new Pool(pool.name(), pool.driver(), pool.status(), space));
        }
        return pools;
    }

    /** @return the names of the daemon's pools, in its order */
    public static @NonNull List<String> names(@NonNull IncusClient incus) throws IOException {
        List<String> names = new ArrayList<>();
        for (Pool pool : listed(incus)) {
            names.add(pool.name());
        }
        return names;
    }

    /**
     * Where the daemon's pools keep their data on its machine: each pool's mount under
     * {@link PrivilegedHelper#INCUS_POOLS}, and the source it was made on where that is a path.
     */
    public static @NonNull List<String> paths(@NonNull IncusClient incus) throws IOException {
        List<String> paths = new ArrayList<>();
        for (Map<String, Object> pool : incus.storagePools()) {
            paths.add(PrivilegedHelper.INCUS_POOLS + "/" + Objects.toString(pool.get("name"), ""));
            if (pool.get("config") instanceof Map<?, ?> config && config.get("source") instanceof String source
                    && source.startsWith("/")) {
                paths.add(source);
            }
        }
        return paths;
    }

    /** @throws IOException when the daemon reports no size for the pool, or does not hold it */
    public static @NonNull DiskSpace space(@NonNull IncusClient incus, @NonNull String pool) throws IOException {
        return spaceOf(pool, incus.storagePoolResources(pool));
    }

    private static @NonNull DiskSpace spaceOf(@NonNull String pool, @NonNull Map<String, Object> resources)
            throws IOException {
        Map<String, Object> space = RawValues.map(resources.get("space"));
        long total = RawValues.longAt(space, "total");
        if (total <= 0) {
            throw new IOException("Incus pool '" + pool + "' reported no space usage");
        }
        return new DiskSpace(total, Math.min(total, Math.max(0, total - RawValues.longAt(space, "used"))));
    }

    /** @return the pool a guest's disks are made on: the one it declares, else the default profile's root pool */
    public static @NonNull String poolFor(@NonNull IncusClient incus, @Nullable String declared) throws IOException {
        return declared != null ? declared : IncusDefinitions.managedPoolName(incus);
    }

    /**
     * The pool a guest's disks land on and its room now; a pool the daemon does not hold is refused in words naming
     * the ones it does.
     *
     * AIDEV-NOTE: the pool is asked for its room first; only a refused ask lists the pools, to tell a pool the daemon
     * does not hold (refused) from a daemon that could not answer (rethrown). The daemon's status for a missing pool's
     * resources is not relied on. One read on the common path.
     *
     * @param declared the pool the guest declares, null for the server's default
     * @throws Violations {@code storage_pool_unknown}
     * @throws IOException when the daemon cannot be asked, or reports no room for a pool it holds
     */
    public static @NonNull Placed placeOn(@NonNull String serverName, @NonNull IncusClient incus,
                                          @Nullable String declared) throws IOException {
        String name = poolFor(incus, declared);
        Map<String, Object> resources;
        try {
            resources = incus.storagePoolResources(name);
        } catch (IOException refused) {
            List<String> names = names(incus);
            if (names.contains(name)) {
                throw refused;
            }
            throw Violations.ofField(GUEST_SETTING, name, HohenheimMicrocopy.VIOLATIONS.of("storage_pool_unknown")
                .withArg("server", serverName).withArg("pool", name).withArg("pools", String.join(", ", names)));
        }
        return new Placed(name, spaceOf(name, resources));
    }

    /**
     * Refuse what needs more than the pool's free room: THE room check of every disk that lands on a pool.
     *
     * @param refusal the caller's words, given the pool's {@code free} room and the {@code need} as arguments
     * @throws Violations the refusal, on the storage pool setting
     */
    public static void requireRoom(@NonNull Placed placed, long needBytes, @NonNull Microcopy refusal) {
        long free = placed.space().freeBytes();
        if (free < needBytes) {
            throw Violations.ofField(GUEST_SETTING, placed.name(), refusal.withArg("free", free)
                .withArg("need", needBytes));
        }
    }

    /**
     * Refuse a guest whose pool the server does not hold, or whose disks do not fit in its pool's free room; judged
     * before the daemon is asked to make anything.
     *
     * AIDEV-NOTE: what is judged is the root disk's DECLARED size plus every data disk not made yet. A guest that
     * declares no root size and has no data disk to make is not judged for room at all: its image's size is known
     * only to the daemon, which refuses it in its own words when the pool is full. Its pool is still judged when it
     * names one.
     *
     * @param declared      the pool the guest declares, null for the server's default
     * @param rootDiskGb    the root disk the guest declares, null when it leaves the size to its image
     * @param dataDiskBytes the data disks still to be made on the pool, 0 for none
     * @throws Violations {@code storage_pool_unknown} or {@code storage_pool_no_room}
     * @throws IOException when the daemon cannot be asked
     */
    public static void requirePlaceable(@NonNull String serverName, @NonNull IncusClient incus,
                                        @Nullable String declared, @Nullable Integer rootDiskGb, long dataDiskBytes)
            throws IOException {
        long need = Math.addExact(rootDiskGb == null ? 0 : ByteUnit.GIGABYTE.bytes(rootDiskGb), dataDiskBytes);
        if (declared == null && need == 0) {
            // The default pool, nothing to fit: nothing to judge, and nothing asked of the daemon.
            return;
        }
        Placed placed = placeOn(serverName, incus, declared);
        requireRoom(placed, need, noRoom(serverName, placed));
    }

    /** @return the words refusing a guest's disks the pool has no room for; {@link #requireRoom} adds the sizes */
    public static @NonNull Microcopy noRoom(@NonNull String serverName, @NonNull Placed placed) {
        return HohenheimMicrocopy.VIOLATIONS.of("storage_pool_no_room").withArg("server", serverName)
            .withArg("pool", placed.name());
    }

    /** The settings member a pool refusal names. */
    private static final String GUEST_SETTING = "settings." + GuestStoragePool.SETTING;

    /** The name of a server read's lines saying its Incus storage pools. */
    public static final String READ_LINE = "incus storage pool ";

    /** The name of an app read's line saying the pool its disks are on. */
    public static final String GUEST_LINE = GuestStoragePool.SETTING;

    /**
     * What a server's read says of its Incus storage pools, one line each with its driver and room, read from its
     * daemon now; a server that does not answer says so in one line. A server of another runtime says nothing.
     *
     * AIDEV-NOTE: only the read of server records asks this (HostParts registers it as a record's read, not a listed
     * one), but a read may name several servers at once: each daemon request has {@link #READ_TIMEOUT_MS}, so a server
     * that does not answer costs that once and is said as not read.
     *
     * @return per server key its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            Row server = id == null ? null : Models.get(HostModel.class).findById(id);
            if (server == null || !HostModel.isIncus(server)) {
                continue;
            }
            List<RecordReadLines.Line> said = new ArrayList<>();
            try {
                IncusClient incus = IncusClients.forHost(server).capped(READ_TIMEOUT_MS);
                String first = IncusDefinitions.managedPoolName(incus);
                for (Pool pool : of(incus)) {
                    said.add(new RecordReadLines.Line(READ_LINE + pool.name(), access.text(words(pool,
                        pool.name().equals(first)))));
                }
                // Where its daemon keeps the images and backups it takes in (IncusStores).
                said.addAll(IncusStores.readLines(incus, access));
            } catch (IOException | RuntimeException unanswered) {
                said.add(new RecordReadLines.Line(READ_LINE.trim(), access.text(HohenheimMicrocopy.STORAGE_AREA
                    .of("incus_pools_unread").withArg("error", String.valueOf(unanswered.getMessage())))));
            }
            lines.put(key, said);
        }
        return lines;
    }

    /** @return one pool as a read says it: its name, whether it is the default, its driver and its room */
    public static @NonNull Microcopy words(@NonNull Pool pool, boolean isDefault) {
        Microcopy room = pool.space() == null ? HohenheimMicrocopy.STORAGE_AREA.of("room_unknown")
            : HohenheimMicrocopy.STORAGE_AREA.of("room").withArg("free", pool.space().freeBytes())
                .withArg("size", pool.space().totalBytes());
        return HohenheimMicrocopy.STORAGE_AREA.of(isDefault ? "incus_pool_read_default" : "incus_pool_read")
            .withArg("name", pool.name()).withArg("driver", pool.driver()).withArg("room", room);
    }

    /**
     * What an app's read says of the pool its disks are on: the pool it declares, else its server's default pool,
     * read once per server; only for an app on an Incus server (the kinds that run there offer the choice).
     *
     * @return per app key its line
     */
    public static @NonNull Map<String, RecordReadLines.Line> guestLines(@NonNull List<Row> apps,
                                                                       @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new LinkedHashMap<>();
        Map<Integer, Row> servers = new LinkedHashMap<>();
        Map<String, Microcopy> defaults = new LinkedHashMap<>();
        for (Row app : apps) {
            Integer hostId = RawValues.parsedInt((Object) app.get(InstanceModel.HOST_ID));
            Row server = hostId == null ? null
                : servers.computeIfAbsent(hostId, id -> Models.get(HostModel.class).findById(id));
            if (server == null || !HostModel.isIncus(server)) {
                continue;
            }
            String declared = GuestStoragePool.declaredIn(RawValues.map(app.get(InstanceModel.SETTINGS)));
            String serverName = String.valueOf((Object) server.get(HostModel.NAME));
            Microcopy said = declared != null ? Microcopy.literal(declared)
                : defaults.computeIfAbsent(serverName, IncusPools::defaultWords);
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)),
                new RecordReadLines.Line(GUEST_LINE, access.text(said)));
        }
        return lines;
    }

    private static @NonNull Microcopy defaultWords(@NonNull String serverName) {
        try {
            return HohenheimMicrocopy.STORAGE_AREA.of("guest_pool_default").withArg("pool",
                IncusDefinitions.managedPoolName(new HostService().incusClientFor(serverName)
                    .capped(READ_TIMEOUT_MS)));
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("INCUS POOLS: no default pool read on", serverName, "-", unanswered.getMessage());
            return HohenheimMicrocopy.STORAGE_AREA.of("guest_pool_unread");
        }
    }

    /** The name of an app read's line saying what its root disk's limit means inside it. */
    public static final String ROOT_DISK_LINE = "root disk";

    /**
     * What an app's read says of its root disk where its pool is a btrfs one: the size, and that {@code df} inside
     * the guest shows the pool, not that limit; the pools of each server read once.
     *
     * @param apps the apps whose root is a folder of their pool (a system container), each with its declared size
     * @return per key of such an app on a btrfs pool, its line; a server that does not answer says nothing
     */
    public static @NonNull Map<String, RecordReadLines.Line> rootDiskLines(@NonNull List<Row> apps,
                                                                          @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new LinkedHashMap<>();
        Map<Integer, Map<String, String>> drivers = new LinkedHashMap<>();
        for (Row app : apps) {
            Integer hostId = RawValues.parsedInt((Object) app.get(InstanceModel.HOST_ID));
            Map<String, Object> settings = RawValues.map(app.get(InstanceModel.SETTINGS));
            Integer sizeGb = RootDisk.declaredGb(settings);
            if (hostId == null || sizeGb == null) {
                continue;
            }
            Map<String, String> pools = drivers.computeIfAbsent(hostId, IncusPools::driversOf);
            String declared = GuestStoragePool.declaredIn(settings);
            if (BTRFS.equals(pools.get(declared != null ? declared : DEFAULT_POOL))) {
                lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), new RecordReadLines.Line(ROOT_DISK_LINE,
                    access.text(HohenheimMicrocopy.INSTANCE.of("root_disk_df_shows_pool")
                        .withArg("size", ByteUnit.GIGABYTE.bytes(sizeGb)))));
            }
        }
        return lines;
    }

    /** The driver of a pool whose root limits are quota groups, which a guest's {@code df} does not show. */
    public static final String BTRFS = "btrfs";

    /**
     * The drivers whose snapshot of a guest is a read-only folder on its server, which a backup to a repository binds
     * as it lies: btrfs, proven live (Incus 7.3, Daystrom 2026-12-18). Every other driver, known or not, is refused
     * until it is proven: zfs mounts a container's dataset only while it runs and keeps a machine as a zvol, lvm and
     * ceph keep block devices, dir snapshots by copying.
     */
    private static final Set<String> SNAPSHOT_FOLDERS = Set.of(BTRFS);

    /** @return whether a pool of this driver keeps a guest's snapshot as a folder a backup can bind */
    public static boolean snapshotIsFolder(@NonNull String driver) {
        return SNAPSHOT_FOLDERS.contains(driver);
    }

    /**
     * @return the driver of the named pool as the daemon reports it
     * @throws IOException when the daemon cannot be asked or holds no such pool
     */
    public static @NonNull String driverOf(@NonNull IncusClient incus, @NonNull String pool) throws IOException {
        for (Pool listed : listed(incus)) {
            if (listed.name().equals(pool)) {
                return listed.driver();
            }
        }
        throw new IOException("The daemon holds no storage pool '" + pool + "'");
    }

    /** The key {@link #driversOf} files the server's default pool's driver under too. */
    private static final String DEFAULT_POOL = "";

    /** @return per pool name of the server its driver, the default pool's under {@link #DEFAULT_POOL} as well */
    private static @NonNull Map<String, String> driversOf(int serverId) {
        Map<String, String> drivers = new LinkedHashMap<>();
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostModel.isIncus(server)) {
            return drivers;
        }
        try {
            IncusClient incus = IncusClients.forHost(server).capped(READ_TIMEOUT_MS);
            for (Pool pool : listed(incus)) {
                drivers.put(pool.name(), pool.driver());
            }
            drivers.put(DEFAULT_POOL, drivers.get(IncusDefinitions.managedPoolName(incus)));
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("INCUS POOLS: no pools read on", server.get(HostModel.NAME), "-", unanswered.getMessage());
        }
        return drivers;
    }
}
