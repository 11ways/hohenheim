package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.StorageNeed;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * THE volume mechanism of the instance tier: Hohenheim-owned host directories under
 * {@code <data_path>/volumes/<instance id>/<name>}, bind-mounted into the workload.
 *
 * AIDEV-NOTE: volumes are keyed to the instance the OPERATOR authors, never to the
 * container that happens to be running. That is the whole reason the deleted
 * {@code SiteVolumes} existed: a gated release mints a NEW release instance row, so a
 * volume derived from the running container's identity is EMPTY on every deploy and the
 * old one is orphaned with the data in it. An application's release containers therefore
 * mount the APPLICATION's volumes, which is what {@link #mountsFor} takes an owner id for.
 *
 * AIDEV-NOTE: the host directory is created through the host's detected {@link
 * VolumeBackend}, not with mkdir. A btrfs host gets a subvolume (quota + snapshot); a host
 * whose backend cannot do it refuses BY NAME. That refusal is the point -- a volume with a
 * quota nothing enforces looks identical to one with a quota until it fills the disk.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceVolumes {

    private InstanceVolumes() {
    }

    /** The directory that holds every volume of one instance on the first storage area. */
    public static @NonNull String rootFor(int instanceId) {
        return VolumeBackends.volumeRoot() + "/" + instanceId;
    }

    /**
     * The host directory of one declared volume on one storage area: {@code <area root>/<instance>/<name>}.
     *
     * @throws Violations {@code volume_name_invalid} when the name is not a plain path segment
     */
    public static @NonNull String pathOn(StorageAreas.@NonNull Area area, int instanceId, @NonNull String name) {
        requirePlainName(name);
        return area.root() + "/" + instanceId + "/" + name;
    }

    /** A declared volume found on its owner's server: its row, the area it lives on and its folder there. */
    record Located(@NonNull Row volume, StorageAreas.@NonNull Area area, @NonNull String hostPath) {

        @NonNull String name() {
            return this.volume.get(InstanceVolumeModel.NAME);
        }
    }

    static @NonNull Located locate(@NonNull Row volume, @NonNull Row server) {
        StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
        return new Located(volume, area, pathOn(area, volume.get(InstanceVolumeModel.INSTANCE_ID),
            volume.get(InstanceVolumeModel.NAME)));
    }

    /**
     * The operations of each area a call reaches, made once per area: a call over several folders asks each area's
     * kind for its own.
     */
    private static final class AreaOperations {

        private final Row server;
        private final Map<String, VolumeOperations> made = new LinkedHashMap<>();
        private @Nullable List<StorageAreas.Area> areas;

        AreaOperations(@NonNull Row server) {
            this.server = server;
        }

        @NonNull VolumeOperations of(StorageAreas.@NonNull Area area) {
            return this.made.computeIfAbsent(area.root(), root -> StorageAreas.operations(this.server, area));
        }

        @NonNull VolumeOperations of(@NonNull Located located) {
            return of(located.area());
        }

        /** @return the operations of the area a path lies on (a folder's, or one of its copies in the area's tree) */
        @NonNull VolumeOperations ofPath(@NonNull String path) {
            return of(areaOf(path));
        }

        /** @return the area a path lies on, the first area for a path under none */
        StorageAreas.@NonNull Area areaOf(@NonNull String path) {
            StorageAreas.Area best = null;
            this.areas = this.areas == null ? StorageAreas.of(this.server) : this.areas;
            for (StorageAreas.Area area : this.areas) {
                boolean under = path.startsWith(area.root() + "/");
                if (under && (best == null || area.root().length() > best.root().length())) {
                    best = area;
                }
            }
            if (best == null) {
                for (StorageAreas.Area area : this.areas) {
                    for (StorageAreas.Area drive : StorageAreas.drivesOf(this.server, area)) {
                        if (path.startsWith(drive.root() + "/")) {
                            return drive;
                        }
                    }
                }
            }
            return best == null ? StorageAreas.first(this.server) : best;
        }

        /**
         * Whether a path is established absent: a further area is mounted and its area answers it is not there.
         *
         * AIDEV-NOTE: unknown is never absent. A further area whose drive is away shows its empty mount point, where
         * every path reads as not there, so it is asked first (AreaStorages.making judges the same); so does any
         * area, the first included, that keeps its data's identity and shows another (AreaData); a shell that did
         * not answer, or an area that cannot tell, is unknown.
         */
        boolean absent(@NonNull String path) {
            try {
                StorageAreas.Area area = areaOf(path);
                if (!area.first() && !HostShell.forHost(this.server).run("mountpoint -q -- "
                        + HostShell.quote(area.mount())).ok()) {
                    return false;
                }
                if (AreaData.hides(this.server, area)) {
                    return false;
                }
                return Boolean.FALSE.equals(of(area).present(path));
            } catch (RuntimeException unknown) {
                Blast.log("VOLUMES: whether", path, "is there is not known -", unknown.getMessage());
                return false;
            }
        }
    }

    /** @return the host directory of a declared volume on the server its owner is on now */
    public static @NonNull String hostPathOf(@NonNull Row volume, @NonNull String serverName) {
        return locate(volume, requireHost(serverName)).hostPath();
    }

    /**
     * @return the host directory of the owner's volume of that name: where its declaration lives, or where a first
     *         declaration of it would be placed (a workspace's home, mounted before its row exists)
     */
    public static @NonNull String hostPathOrPlacement(int ownerInstanceId, @NonNull String name) {
        Row server = serverOfOwner(ownerInstanceId);
        if (server == null) {
            return hostPathFor(ownerInstanceId, name);
        }
        Row volume = declaredNamed(ownerInstanceId, name);
        return volume != null ? locate(volume, server).hostPath()
            : pathOn(placementFor(ownerInstanceId, server), ownerInstanceId, name);
    }

    /** @return the area a declared volume lives on, on the server its owner is on now */
    public static StorageAreas.@NonNull Area areaOf(@NonNull Row volume, @NonNull String serverName) {
        return StorageAreas.ofVolume(volume, requireHost(serverName));
    }

    /**
     * The host directory of one declared volume.
     *
     * @throws Violations when the name is not a plain path segment -- the derivation IS the
     *         containment guarantee, so a name carrying a slash or a {@code ..} would put
     *         the mount outside the volume root that {@code ContainerHardening} checks
     */
    public static @NonNull String hostPathFor(int instanceId, @NonNull String name) {
        requirePlainName(name);
        return rootFor(instanceId) + "/" + name;
    }

    /**
     * The instance whose volume directory a host path names -- the INVERSE of
     * {@link #hostPathFor}, and the reason the container funnel can test containment
     * structurally instead of trusting that nothing else ever mints a bind source.
     *
     * AIDEV-NOTE: it recognises exactly what {@link #pathOn} could have produced and
     * nothing else: a storage area's root, then an all-digits instance id, then ONE plain volume
     * name. Two segments, never more -- a deeper path, a traversal, a stray directory
     * beside the volume root and a non-numeric first segment all answer null, which the
     * funnel reads as "refuse". Fail closed by construction: a shape this cannot parse is
     * never a shape it permits.
     *
     * @return the owning instance id, or null when this is not a path this class mints
     */
    public static @Nullable Integer instanceOfHostPath(@NonNull String hostPath) {

        String root = null;
        for (String candidate : StorageAreas.allRoots()) {
            if (hostPath.startsWith(candidate + "/") && (root == null || candidate.length() > root.length())) {
                root = candidate;
            }
        }

        if (root == null) {
            return null;
        }

        String[] segments = hostPath.substring(root.length() + 1).split("/", -1);

        if (segments.length != 2 || segments[0].isEmpty()) {
            return null;
        }

        for (int index = 0; index < segments[0].length(); index++) {
            char digit = segments[0].charAt(index);
            if (digit < '0' || digit > '9') {
                return null;
            }
        }

        try {
            requirePlainName(segments[1]);
            return Integer.valueOf(segments[0]);
        } catch (Violations | NumberFormatException notAVolumePath) {
            return null;
        }
    }

    /**
     * The container paths of those binds whose folder's declaration names who it is given to: that owner's, which a
     * files sibling never gives to the image's own user.
     *
     * @param binds host path to container path, as a spec carries them
     */
    public static @NonNull Set<String> mountsWithDeclaredOwner(@NonNull Map<String, String> binds) {
        Set<String> owned = new LinkedHashSet<>();
        binds.forEach((hostPath, containerPath) -> {
            Integer instanceId = instanceOfHostPath(hostPath);
            Row volume = instanceId == null ? null : declaredNamed(instanceId, PosixPaths.nameOf(hostPath));
            if (volume != null && Owner.of(volume) != null) {
                owned.add(containerPath);
            }
        });
        return owned;
    }

    /**
     * THE containment refusal both container drivers apply to a bind source: a host path
     * must be a volume directory the mounting instance may mount.
     *
     * AIDEV-NOTE: it lives HERE, beside the minter, and both transports call it -- the
     * Docker funnel ({@code ContainerHardening.requireOwnVolumeSource}) and the Incus disk
     * devices ({@code IncusDefinitions.bindDevices}). Two spellings of this rule is how
     * one driver ends up permitting what the other refuses, and the Incus lane had NO
     * containment check at all until 2026-08-23 -- not even the volume-root bound.
     *
     * AIDEV-NOTE: the one permit beside an app's own folders is a shared folder the app holds a use of
     * ({@link SharedFolders#readOnlyFor}), asked of the use rows and never of the spec, and its answer says how the
     * driver must mount it: a use that only reads is a read-only MOUNT, so the kernel refuses its writes whoever the
     * workload runs as.
     *
     * @return whether the driver must mount it read only
     * @throws IllegalArgumentException naming the path, the mounting instance and the
     *         instance the directory actually belongs to
     */
    public static boolean requireMountableBy(@NonNull String hostPath, int instanceId) {

        Integer volumeOwner = instanceOfHostPath(hostPath);

        if (volumeOwner == null) {
            Boolean readOnly = SharedFolders.readOnlyFor(hostPath, instanceId);
            if (readOnly != null) {
                return readOnly;
            }
            throw new ContainerHardening.Refused("REFUSED to create container: host path '"
                + hostPath + "' is not a volume directory InstanceVolumes could have minted"
                + " (<volume root>/<instance id>/<volume name>) nor a shared folder instance #" + instanceId
                + " holds a use of. The derivation IS the"
                + " containment guarantee, so a path this policy cannot attribute to an"
                + " instance is refused rather than trusted.");
        }

        if (!mayMountVolumesOf(instanceId, volumeOwner)) {
            throw new ContainerHardening.Refused("REFUSED to create container: instance #"
                + instanceId + " would bind '" + hostPath + "', which is a volume directory"
                + " of instance #" + volumeOwner + ". A workload mounts its OWN volumes,"
                + " and a release additionally mounts those of the application that"
                + " generated it; nothing else. Being under the volume root is the outer"
                + " bound, never permission to reach another tenant's data.");
        }
        return false;
    }

    /**
     * @param shared the mounting instance's shared-folder mounts, read once for all its binds (SharedFolders.mountsOf)
     * @return whether the driver mounts that path read only for that instance: a shared folder its use only reads;
     *         an own folder, or a path the containment rule refuses anyway, never
     */
    public static boolean readOnlyMount(@NonNull String hostPath, @NonNull List<SharedFolders.Mount> shared) {
        return instanceOfHostPath(hostPath) == null && Boolean.TRUE.equals(SharedFolders.readOnlyAmong(shared,
            hostPath));
    }

    /**
     * Whether a workload of one instance may mount a volume directory owned by another.
     *
     * AIDEV-NOTE: the owner question is already answered once, by
     * {@link ApplicationReleases#linkOwnerOf} ("a release carries neither links nor
     * volumes, its application carries both") -- this asks that SAME derivation from the
     * containment side rather than being a second rule that could disagree with it. The
     * relation is read off the instance RECORD ({@code generated_for_*}), never off the
     * spec, so a caller cannot declare itself into another instance's data.
     *
     * @return false whenever the relation cannot be established -- an unreadable model, no
     *         datasource in scope, a row that is gone -- because "cannot verify" and
     *         "permitted" must never be the same answer here
     */
    public static boolean mayMountVolumesOf(int instanceId, int volumeOwnerId) {

        if (instanceId == volumeOwnerId) {
            return true;
        }

        try {
            Row instance = Models.get(InstanceModel.class).findById(instanceId);
            return instance != null && ApplicationReleases.linkOwnerOf(instance) == volumeOwnerId;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** This instance's declared volumes, name-ordered. */
    public static @NonNull List<Row> declaredFor(int instanceId) {
        return Models.get(InstanceVolumeModel.class).findByInstanceId(instanceId);
    }

    /** @return whether the instance declares any volume */
    public static boolean declaresAny(int instanceId) {
        return Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(instanceId))
            .count() > 0;
    }

    /** @return whether Hohenheim keeps the folder's files ({@link InstanceVolumeModel#KEPT}), a row without it too */
    public static boolean kept(@NonNull Row volume) {
        return !Boolean.FALSE.equals(volume.get(InstanceVolumeModel.KEPT));
    }

    /** @return whether the folder's files never change once written ({@link InstanceVolumeModel#WRITE_ONCE}) */
    public static boolean writeOnce(@NonNull Row volume) {
        return Boolean.TRUE.equals(volume.get(InstanceVolumeModel.WRITE_ONCE));
    }

    /** @return the owner's kept folders whose files never change once written, name-ordered ({@link WriteOnceFolders}) */
    public static @NonNull List<Row> writeOnceFor(int instanceId) {
        return declaredFor(instanceId).stream().filter(volume -> kept(volume) && writeOnce(volume)).toList();
    }

    /** @return whether a copy of the folder at an instant is what keeps its files: kept, and not write-once */
    static boolean heldByCopies(@NonNull Row volume) {
        return kept(volume) && !writeOnce(volume);
    }

    /**
     * THE folders whose files an act that keeps them reads at an instant: a release's snapshot, an app snapshot, a
     * backup's archive, a copy. A folder that is not kept is left out of each, its declaration carried where one
     * travels; so is one whose files never change, which its backup sends by itself ({@link WriteOnceFolders}).
     *
     * @return the owner's declared folders held by copies, name-ordered
     */
    public static @NonNull List<Row> keptFor(int instanceId) {
        List<Row> kept = new ArrayList<>();
        for (Row volume : declaredFor(instanceId)) {
            if (heldByCopies(volume)) {
                kept.add(volume);
            }
        }
        return kept;
    }

    /** @return whether the owner keeps any declared folder: whether a backup or a snapshot holds one still */
    public static boolean keepsAny(int instanceId) {
        return !keptFor(instanceId).isEmpty();
    }

    /** @return which of these owners keep a declared folder a copy holds ({@link #keptFor}), in one read */
    static @NonNull Set<Integer> keepingAny(@NonNull Collection<Integer> owners) {
        Set<Integer> keeping = new HashSet<>();
        for (Row volume : owners.isEmpty() ? List.<Row>of() : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(List.copyOf(owners))).all()) {
            if (heldByCopies(volume)) {
                keeping.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
            }
        }
        return keeping;
    }

    /** @return the names of the owner's declared folders that are not kept, name-ordered */
    public static @NonNull List<String> notKeptNames(int instanceId) {
        List<String> names = new ArrayList<>();
        for (Row volume : declaredFor(instanceId)) {
            if (!kept(volume)) {
                names.add(volume.get(InstanceVolumeModel.NAME));
            }
        }
        return names;
    }

    /**
     * Marks the declared folder kept or not as the declaration it was made from carries it (a backup, a copy's source,
     * a move); a folder an operator declares takes the fact through {@link #declareOnHost} and its confirmation.
     */
    public static void markKept(@NonNull Row volume, boolean kept) {
        if (kept(volume) != kept) {
            volume.set(InstanceVolumeModel.KEPT, kept);
            Models.get(InstanceVolumeModel.class).save(volume);
        }
    }

    /**
     * Whether a declaration keeps the folder's files.
     *
     * AIDEV-NOTE: a kept folder made not kept loses nothing already kept: the snapshots, release copies and backups
     * taken so far hold its files until they are deleted; only the acts after it leave the folder out. So it is the
     * person's to choose, once told (SM2, 2026-12-18; V1 had made it one way only).
     *
     * @param asked   the fact a declaration asks, null to keep the stored one
     * @param dropped whether the caller confirmed that a kept folder becomes not kept
     * @return the fact asked, else the stored one, else kept
     * @throws Violations {@code volume_kept_confirm} for a kept folder asked not to be kept without that confirmation,
     *                    saying what the snapshots and backups taken so far keep
     */
    private static boolean keptOf(@NonNull String name, @Nullable Row stored, @Nullable Boolean asked,
                                  boolean dropped) {
        boolean held = stored == null || stored.get(InstanceVolumeModel.ID) == null || kept(stored);
        if (stored != null && stored.get(InstanceVolumeModel.ID) != null && held && Boolean.FALSE.equals(asked)
                && !dropped) {
            throw Violations.ofField(InstanceVolumeModel.KEPT.getName(), false,
                HohenheimMicrocopy.VIOLATIONS.of("volume_kept_confirm").withArg("name", name));
        }
        return asked != null ? asked : held;
    }

    /**
     * Refuses, before anything is made or moved, a kept folder on an area whose kind takes no instant snapshot of a
     * running folder when its owner's kind asks one: every release of a release-managed app snapshots its kept folders
     * while the app serves (ReleaseEngine), which no copy can stand in for.
     *
     * AIDEV-NOTE: an owner of another kind keeps such a folder: its backup holds it still by a stop and a copy
     * (SnapshotInstant), and only its kept app snapshot is refused, at that act. An unknown kind asks one: fail closed.
     *
     * @param owner the owner's kind, null when it is unknown
     * @throws Violations {@code volume_kept_needs_snapshots} naming the folder, the area, its kind and the server's
     *                    areas that take snapshots, or {@code volume_kept_needs_snapshots_none} when it has none
     */
    static void requireKeepable(@Nullable InstanceKindHandler owner, @NonNull Row server,
                                StorageAreas.@NonNull Area area, @NonNull String name, boolean kept) {
        // An area whose kind this build cannot make folders on at all is refused by the make itself, in its own words.
        if (!kept || !area.kind().isImplemented() || area.kind().supportsSnapshot()
                || (owner != null && !owner.releaseManaged())) {
            return;
        }
        List<Microcopy> offered = new ArrayList<>();
        for (StorageAreas.Area other : StorageAreas.of(server)) {
            if (other.kind().supportsSnapshot()) {
                offered.add(other.words());
            }
        }
        throw Violations.ofField(InstanceVolumeModel.KEPT.getName(), true, HohenheimMicrocopy.VIOLATIONS
            .of(offered.isEmpty() ? "volume_kept_needs_snapshots_none" : "volume_kept_needs_snapshots")
            .withArg("name", name).withArg("area", area.words()).withArg("kind", area.kind().label())
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
            .withArg("areas", Microcopy.list(offered)));
    }

    /** @return whether any declared volume forbids two workloads holding it at once */
    public static boolean hasExclusive(int instanceId) {
        for (Row volume : declaredFor(instanceId)) {
            if (Boolean.TRUE.equals(volume.get(InstanceVolumeModel.EXCLUSIVE))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Declare a volume on an instance, or update the declaration that is already there, its overwritten-in-place
     * mark kept (a new one is copy-on-write unless its kind prefers otherwise, {@link #overwrittenInPlace}).
     *
     * @return the stored row
     */
    public static @NonNull Row declare(int instanceId, @NonNull String name,
                                       @NonNull String containerPath, @Nullable Long quotaBytes,
                                       boolean exclusive) {
        return declare(instanceId, name, containerPath, quotaBytes, exclusive, null, null);
    }

    /**
     * {@link #declare(int, String, String, Long, boolean)}, saying whether its files are overwritten in place.
     *
     * AIDEV-NOTE: the reviewed version guards the service's actual save, including edits made after the operation
     * loaded. The in-place mark is fixed once the volume is declared: its folder may hold files, which the filesystem
     * would leave copy-on-write.
     *
     * @param inPlace whether its files are overwritten in place; null keeps the stored mark (a new volume: its kind's)
     * @throws Violations {@code volume_in_place_fixed} for a declared volume asked to change its mark
     */
    public static @NonNull Row declare(int instanceId, @NonNull String name,
                                       @NonNull String containerPath, @Nullable Long quotaBytes,
                                       boolean exclusive, @Nullable Boolean inPlace,
                                       @Nullable Long reviewedVersion) {
        return declare(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, null, false,
            null, null, null);
    }

    /**
     * {@link #declare(int, String, String, Long, boolean, Boolean, Long)}, a NEW volume on the area given, or placed
     * ({@link #placementFor}) when none is; a declared volume keeps its area, which only the move changes.
     *
     * @param ownerGiven whether {@code owner} is the declaration's (null then leaves the folder as made); false keeps
     *                   the stored one
     * @param kept       whether its files are kept, its caller having judged the change ({@link #keptOf}); null keeps
     *                   the stored fact (a new volume: kept)
     * @param writeOnce  whether its files never change once written; null keeps the stored fact (a new volume: not)
     */
    private static @NonNull Row declare(int instanceId, @NonNull String name,
                                        @NonNull String containerPath, @Nullable Long quotaBytes,
                                        boolean exclusive, @Nullable Boolean inPlace,
                                        @Nullable Long reviewedVersion, StorageAreas.@Nullable Area area,
                                        boolean ownerGiven, @Nullable Owner owner, @Nullable Boolean kept,
                                        @Nullable Boolean writeOnce) {
        requirePlainName(name);
        InstanceVolumeModel model = Models.get(InstanceVolumeModel.class);
        Row volume = declaredNamed(instanceId, name);
        Row server = serverOfOwner(instanceId);
        if (volume == null) {
            if (reviewedVersion != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
            }
            volume = model.createEmptyRow();
            volume.set(InstanceVolumeModel.INSTANCE_ID, instanceId);
            volume.set(InstanceVolumeModel.NAME, name);
            StorageAreas.Area placed = area != null ? area : server == null ? null : placementFor(instanceId, server);
            volume.set(InstanceVolumeModel.AREA_ID, placed == null ? null : placed.id());
            volume.set(InstanceVolumeModel.POOL_MEMBER_ID, placed == null || placed.drive() == null ? null
                : placed.drive().memberId());
        }
        volume.set(InstanceVolumeModel.CONTAINER_PATH, containerPath);
        volume.set(InstanceVolumeModel.QUOTA_BYTES, quotaBytes);
        volume.set(InstanceVolumeModel.EXCLUSIVE, exclusive);
        volume.set(InstanceVolumeModel.IN_PLACE, inPlaceOf(name, volume, inPlace));
        if (kept != null) {
            volume.set(InstanceVolumeModel.KEPT, kept);
        } else if (volume.get(InstanceVolumeModel.ID) == null) {
            volume.set(InstanceVolumeModel.KEPT, true);
        }
        if (writeOnce != null) {
            volume.set(InstanceVolumeModel.WRITE_ONCE, writeOnce);
        }
        if (ownerGiven) {
            volume.set(InstanceVolumeModel.OWNER_UID, owner == null ? null : owner.uid());
            volume.set(InstanceVolumeModel.OWNER_GID, owner == null ? null : owner.gid());
        }
        volume.set(InstanceVolumeModel.HOST_PATH, server == null ? hostPathFor(instanceId, name)
            : locate(volume, server).hostPath());
        if (reviewedVersion != null) {
            volume.set(InstanceVolumeModel.VERSION, Math.toIntExact(reviewedVersion));
        }
        // AIDEV-NOTE: declaration writers do not own observations; a concurrent usage refresh must survive.
        volume.remove(InstanceVolumeModel.USED_BYTES.getName());
        volume.remove(InstanceVolumeModel.OBSERVED_AT.getName());
        model.save(volume);
        return volume;
    }

    /**
     * {@link #declare}, the volume's host directory created on the owner's host first with its quota, its
     * overwritten-in-place mark (its own, or its kind's preference where the host can) and its kind's volume owner, so
     * files can be put into it before the owner's first deploy.
     *
     * AIDEV-NOTE: a NEW volume's directory comes BEFORE its row, so a host that cannot deliver a volume refuses the
     * declaration by name instead of leaving one no deploy can mount. A declared volume's row comes first: a stale
     * review is refused before its folder takes a changed size limit, and a host that then refuses the folder throws
     * inside the declaration's command, which takes the row back.
     *
     * @param inPlace whether its files are overwritten in place; null keeps the stored mark (a new volume: none)
     * @throws Violations naming the backend when the owner's host cannot deliver a volume, or one overwritten in place;
     *                    the kind's refusal ({@link InstanceKindHandler#foldersRefusal}) for an owner given no folders
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, null);
    }

    /**
     * {@link #declareOnHost(int, String, String, Long, boolean, Boolean)} of a reviewed declaration: its folder takes a
     * changed size limit at once, a limit taken away included, once the row took it; a declared volume keeps the owner
     * its folder is given to.
     *
     * @param reviewedVersion the version the change was reviewed at, null for a new volume
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace, @Nullable Long reviewedVersion) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, false,
            null, null, null, null, false, null);
    }

    /**
     * {@link #declareOnHost(int, String, String, Long, boolean, Boolean, Long)} naming who the folder itself is given
     * to: a new folder is made given to it, and a declared one is given to a changed owner at once.
     *
     * AIDEV-NOTE: the folder ITSELF only, never what it holds: a recursive change on a folder of millions of files is
     * minutes of host I/O and would overwrite owners the app set on purpose. An owner taken away leaves the folder as
     * it is: who made it is not known any more. A kind that gives its folders to its own user (a workspace, an
     * application running as its own user) refuses an owner by hand.
     *
     * @param owner who the folder is given to, null for a folder left as made
     * @throws Violations {@code volume_owner_by_kind} for an owner on a folder its kind gives to its own user
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace, @Nullable Long reviewedVersion,
                                             @Nullable Owner owner) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, owner,
            null);
    }

    /**
     * {@link #declareOnHost(int, String, String, Long, boolean, Boolean, Long, Owner)} naming the storage area a NEW
     * volume's folder is made on, so a folder lands where it is asked in one act instead of being moved there after.
     *
     * @param area the area's name or mount point; null places a new folder ({@link #placementFor}). A declared volume
     *             naming another area than its own is refused: only its move changes it.
     * @throws Violations {@code storage_area_unknown}, {@code volume_area_unusable} for a size limit on an area that
     *                    keeps none, {@code volume_area_by_move} for a declared volume asked onto another area
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace, @Nullable Long reviewedVersion,
                                             @Nullable Owner owner, @Nullable String area) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, true,
            owner, null, area, null, false, null);
    }

    /**
     * {@link #declareOnHost(int, String, String, Long, boolean, Boolean, Long, Owner, String)} saying whether its files
     * are kept ({@link InstanceVolumeModel#KEPT}); a kept folder asked not to be kept is refused unconfirmed.
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace, @Nullable Long reviewedVersion,
                                             @Nullable Owner owner, @Nullable String area, @Nullable Boolean kept) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, owner,
            area, kept, false, null);
    }

    /**
     * {@link #declareOnHost(int, String, String, Long, boolean, Boolean, Long, Owner, String, Boolean)} with whether
     * the caller confirmed that a kept folder becomes not kept.
     *
     * @param kept         whether its files are kept; null keeps the stored fact (a new volume: kept)
     * @param keptDropped  whether the caller confirmed that a kept folder asked not to be kept becomes so
     * @param writeOnce    whether its files never change once written, which asks no instant snapshot of its area; null
     *                     keeps the stored fact (a new volume: not)
     * @throws Violations {@code volume_kept_confirm} for a kept folder asked not to be kept unconfirmed, {@code
     *                    volume_kept_needs_snapshots} ({@link #requireKeepable}) for a folder made, or made kept, on an
     *                    area its owner's releases cannot snapshot, before anything is made or changed
     */
    public static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                             @Nullable Long quotaBytes, boolean exclusive,
                                             @Nullable Boolean inPlace, @Nullable Long reviewedVersion,
                                             @Nullable Owner owner, @Nullable String area, @Nullable Boolean kept,
                                             boolean keptDropped, @Nullable Boolean writeOnce) {
        return declareOnHost(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, reviewedVersion, true,
            owner, null, area, kept, keptDropped, writeOnce);
    }

    /**
     * Declares a folder that stands whole on one drive of a pool of drives as they are and makes it there; how much it
     * may hold is its owner's kind to keep, as no size limit is set on such a drive.
     *
     * @param drive the drive, one of {@link StorageAreas#drivesOf}
     * @return its declaration
     */
    public static @NonNull Row declareOnDrive(int instanceId, @NonNull String name, @NonNull String containerPath,
                                              StorageAreas.@NonNull Area drive) {
        return declareOnHost(instanceId, name, containerPath, null, false, null, null, true, null, drive, null, null,
            false, null);
    }

    /**
     * @param ownerGiven whether {@code owner} is the declaration's; false keeps the stored one, which a folder made
     *                   anew is given to
     * @param on         where a new folder goes, null to read it off {@code areaAsked}
     */
    private static @NonNull Row declareOnHost(int instanceId, @NonNull String name, @NonNull String containerPath,
                                              @Nullable Long quotaBytes, boolean exclusive,
                                              @Nullable Boolean inPlace, @Nullable Long reviewedVersion,
                                              boolean ownerGiven, @Nullable Owner asked,
                                              StorageAreas.@Nullable Area on, @Nullable String areaAsked,
                                              @Nullable Boolean keptAsked, boolean keptDropped,
                                              @Nullable Boolean writeOnceAsked) {
        requirePlainName(name);
        Row ownerRow = Models.get(InstanceModel.class).findById(instanceId);
        String serverName = HostModel.canonicalNameOf(ownerRow == null ? null : ownerRow.get(InstanceModel.HOST_ID));
        InstanceKindHandler handler = ownerRow == null ? null : InstanceKinds.handlerOf(ownerRow);
        Microcopy refused = handler == null ? null : handler.foldersRefusal(ownerRow);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        Integer ownerUid = handler == null ? null : handler.volumeOwnerUid(instanceId, serverName);
        if (ownerGiven && asked != null && ownerUid != null) {
            throw Violations.ofField(InstanceVolumeModel.OWNER_UID.getName(), asked.uid(),
                HohenheimMicrocopy.VIOLATIONS.of("volume_owner_by_kind").withArg("name", name)
                    .withArg("uid", String.valueOf(ownerUid)));
        }
        Row stored = declaredNamed(instanceId, name);
        Owner had = stored == null ? null : Owner.of(stored);
        Owner owner = ownerGiven ? asked : had;
        boolean marked = inPlaceOf(name, stored, inPlace);
        boolean keeps = keptOf(name, stored, keptAsked, keptDropped);
        Row server = requireHost(serverName);
        // A new folder goes on the area asked, else where its owner's kind asks; a declared one stays on its area,
        // which only the move (FolderAreaMoves) changes.
        StorageAreas.Area named = on != null ? on
            : areaAsked == null || areaAsked.isBlank() ? null : StorageAreas.named(server, areaAsked);
        StorageAreas.Area area = stored != null ? StorageAreas.ofVolume(stored, server)
            : named != null ? named : placementFor(instanceId, server);
        if (named != null && stored != null && named.id() != area.id()) {
            throw Violations.ofField("area", areaAsked,
                HohenheimMicrocopy.VIOLATIONS.of("volume_area_by_move").withArg("name", name)
                    .withArg("area", area.words()));
        }
        if (named != null && stored == null && quotaBytes != null && !named.kind().supportsQuota()) {
            throw Violations.ofField("area", areaAsked,
                HohenheimMicrocopy.VIOLATIONS.of("volume_area_unusable").withArg("name", name)
                    .withArg("area", named.words()).withArg("kind", named.kind().label()));
        }
        boolean snapshots = keeps && !(writeOnceAsked != null ? writeOnceAsked : stored != null && writeOnce(stored));
        // Made, or made one copies hold: refused before anything is made where its owner's releases cannot snapshot it.
        if (stored == null || (!heldByCopies(stored) && snapshots)) {
            requireKeepable(handler, server, area, name, snapshots);
        }
        String hostPath = pathOn(area, instanceId, name);
        if (marked) {
            requireInPlaceOn(server, area, name);
        }
        boolean prefers = handler != null && handler.volumesOverwrittenInPlace();
        VolumeOperations operations = StorageAreas.operations(server, area);
        boolean written = overwrittenInPlace(marked, prefers, area.kind());
        if (stored == null && reviewedVersion == null) {
            boolean made = materialize(operations, hostPath, quotaBytes, true, ownerUid, owner, written, name, server);
            if (owner != null && !made) {
                // A folder found standing at the path (one a removal left) is given to the owner all the same.
                owner.give(operations, hostPath);
            }
            return declare(instanceId, name, containerPath, quotaBytes, exclusive, marked, null, area, ownerGiven,
                owner, keeps, writeOnceAsked);
        }
        Long held = stored == null ? null : stored.get(InstanceVolumeModel.QUOTA_BYTES);
        if (stored != null) {
            requireLimitAboveUsed(operations, hostPath, name, quotaBytes, held);
        }
        Row saved = declare(instanceId, name, containerPath, quotaBytes, exclusive, marked, reviewedVersion, null,
            ownerGiven, owner, keeps, writeOnceAsked);
        boolean made = materialize(operations, hostPath, quotaBytes,
            !Objects.equals(limitOf(quotaBytes), limitOf(held)), ownerUid, owner, written, name, server);
        if ((quotaBytes == null || quotaBytes <= 0) && held != null && held > 0) {
            operations.setQuota(hostPath, null);
        }
        if (owner != null && !made && !owner.equals(had)) {
            owner.give(operations, hostPath);
        }
        return saved;
    }

    /**
     * Who a declared folder itself is given to: a user number and a group number, each above 0, as the app's image
     * runs its program.
     */
    public record Owner(int uid, int gid) {

        /**
         * @param uid the user number asked, null for none
         * @param gid the group number asked, null for the user's own number
         * @return the owner, null when neither is asked
         * @throws Violations {@code volume_owner_invalid} for a number not above 0, or a group asked without a user
         */
        public static @Nullable Owner declared(@Nullable Integer uid, @Nullable Integer gid) {
            if (uid == null && gid == null) {
                return null;
            }
            if (uid == null || uid <= 0) {
                throw Violations.ofField(InstanceVolumeModel.OWNER_UID.getName(), uid,
                    HohenheimMicrocopy.VIOLATIONS.of("volume_owner_invalid"));
            }
            if (gid != null && gid <= 0) {
                throw Violations.ofField(InstanceVolumeModel.OWNER_GID.getName(), gid,
                    HohenheimMicrocopy.VIOLATIONS.of("volume_owner_invalid"));
            }
            return new Owner(uid, gid == null ? uid : gid);
        }

        /** @return the owner a declared volume's folder is given to, null for one left as made */
        public static @Nullable Owner of(@NonNull Row volume) {
            Integer uid = volume.get(InstanceVolumeModel.OWNER_UID);
            Integer gid = volume.get(InstanceVolumeModel.OWNER_GID);
            return uid == null ? null : new Owner(uid, gid == null ? uid : gid);
        }

        /** Gives the folder itself, never what it holds, to this owner. */
        void give(@NonNull VolumeOperations operations, @NonNull String hostPath) {
            operations.ownAs(hostPath, this.uid, this.gid);
        }
    }

    /**
     * Refuses a new or lowered size limit below what the folder holds now, read off its backend's own accounting: the
     * backend would take it and stop every write at once (R10 N2).
     *
     * AIDEV-NOTE: a raised limit, or one taken away, is never refused, also on a folder already over its limit: that is
     * the way out. A folder its backend has not counted (accounting off on a fresh volume root) is measured first, its
     * accounting switched on through the backend ({@link VolumeOperations#measure}); while the backend still cannot
     * count it, the limit is refused in words, never taken: R12 B2 proved a limit taken on "not measured" locks a
     * running world.
     *
     * @throws Violations {@code volume_limit_below_used} naming the used size and the limit, or
     *                    {@code volume_limit_use_unknown} while the folder's use is not known yet, before anything of
     *                    the limit changed
     */
    private static void requireLimitAboveUsed(@NonNull VolumeOperations operations, @NonNull String hostPath,
                                              @NonNull String name, @Nullable Long limit, @Nullable Long held) {
        if (limit == null || limit <= 0 || (held != null && held > 0 && limit >= held)) {
            return;
        }
        long used = operations.measure(hostPath, held);
        if (used < 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_limit_use_unknown")
                .withArg("name", name).withArg("limit", limit));
        }
        if (used > limit) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_limit_below_used")
                .withArg("name", name).withArg("used", used).withArg("limit", limit));
        }
    }

    /** @return the owner's declaration of that name, null for none */
    static @Nullable Row declaredNamed(int instanceId, @NonNull String name) {
        return Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceVolumeModel.NAME.eq(name))
            .first();
    }
    /**
     * Marks the declared folder one Hohenheim alone writes, or not, as the declaration it was made from carries it (a
     * template, a backup, a copy's source); read in the file manager and over SFTP, never changed there.
     */
    public static void markManaged(@NonNull Row volume, boolean managed) {
        if (Boolean.TRUE.equals(volume.get(InstanceVolumeModel.MANAGED)) != managed) {
            volume.set(InstanceVolumeModel.MANAGED, managed);
            Models.get(InstanceVolumeModel.class).save(volume);
        }
    }


    /**
     * @param asked the mark a declaration asks, null to keep the stored one
     * @return whether the declaration marks the volume's files overwritten in place: the stored mark, else the one
     *         asked; its kind's preference is no mark ({@link #overwrittenInPlace})
     * @throws Violations {@code volume_in_place_fixed} for a declared volume asked to change its mark
     */
    private static boolean inPlaceOf(@NonNull String name, @Nullable Row stored, @Nullable Boolean asked) {
        Boolean held = stored == null || stored.get(InstanceVolumeModel.ID) == null ? null
            : Boolean.TRUE.equals(stored.get(InstanceVolumeModel.IN_PLACE));
        if (held != null && asked != null && held != asked) {
            throw Violations.ofField(InstanceVolumeModel.IN_PLACE.getName(), asked,
                HohenheimMicrocopy.VIOLATIONS.of("volume_in_place_fixed").withArg("name", name));
        }
        return held != null ? held : Boolean.TRUE.equals(asked);
    }

    /**
     * THE answer whether a volume's folder is overwritten in place: its declaration's mark, or its kind's preference
     * where the host's storage can.
     *
     * AIDEV-NOTE: a kind's statement (a database's) is a preference, never a refusal: on storage that copies every
     * write (ZFS) its folder is made the backend's way and the reads say so ({@link #inPlaceWords}). A declaration's
     * own mark is an operator's or a template's demand, refused on such storage ({@link #requireInPlaceOn}).
     *
     * @param marked  the declaration's own mark
     * @param prefers whether the owner's kind prefers its folders overwritten in place
     */
    public static boolean overwrittenInPlace(boolean marked, boolean prefers, @NonNull VolumeBackend backend) {
        return marked || prefers && backend.supportsOverwriteInPlace();
    }

    /**
     * How a volume's files are written, as an app's read and its Volumes tab say it.
     *
     * @return "overwritten in place", "this host's storage always copies on write" for a kind's preference the host
     *         cannot have, or null for a plain copy-on-write folder
     */
    public static @Nullable Microcopy inPlaceWords(boolean marked, boolean prefers, @NonNull VolumeBackend backend) {
        if (overwrittenInPlace(marked, prefers, backend)) {
            return HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_overwritten_in_place");
        }
        return prefers ? HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_always_copies").withArg("backend",
            backend.label()) : null;
    }

    /**
     * What a read says of one declared volume: where it is mounted, its use against its size limit or that it has
     * none, and how its files are written where that is said ({@link #inPlaceWords}); an app's read leads with its
     * code, which its reader acts on.
     *
     * @param code    the volume's code, null where the reader is told of its folder alone (a database server's read)
     * @param prefers whether the owner's kind prefers its folders overwritten in place
     * @param server  the server the owner is on, whose storage area the line names; null for an owner on none
     * @return the line, named by the volume's name
     */
    public static RecordReadLines.@NonNull Line readLine(@NonNull Row volume, @Nullable String code, boolean prefers,
                                                         @Nullable Row server, @NonNull AccessContext access) {
        StorageAreas.Area area = server == null ? null : StorageAreas.ofVolume(volume, server);
        VolumeBackend backend = area == null ? VolumeBackend.UNCHECKED : area.kind();
        boolean marked = Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE));
        Microcopy how = inPlaceWords(marked, prefers, backend);
        if (how != null && !marked && prefers) {
            // Its own mark (the form's in_place) is off: the kind's preference is what the line says, never the mark
            // (R18 D5: "in_place: false" beside "Overwritten in place").
            how = HohenheimMicrocopy.INSTANCE_VOLUME.of("kind_prefers_in_place").withArg("how", how);
        }
        Microcopy said = (how == null ? HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read")
            : HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_written").withArg("how", how))
            .withArg("path", String.valueOf((Object) volume.get(InstanceVolumeModel.CONTAINER_PATH)))
            .withArg("use", useWords(volume));
        boolean kept = kept(volume);
        if (area != null) {
            // A folder not kept asks nothing of its area: no snapshot of it is ever taken.
            said = HohenheimMicrocopy.STORAGE_AREA.of("volume_read_on").withArg("read", said)
                .withArg("where", heldByCopies(volume) ? StorageAreas.words(area, server,
                    needOf(volume.get(InstanceVolumeModel.INSTANCE_ID))) : StorageAreas.onWords(area));
        }
        if (!kept) {
            said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_not_kept").withArg("read", said);
        } else if (writeOnce(volume)) {
            said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_write_once").withArg("read", said);
            InsideFolders inside = InsideFolders.of(volume);
            if (!inside.leftOut().isEmpty()) {
                said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_left_out").withArg("read", said)
                    .withArg("folders", String.join(", ", inside.leftOut()));
            }
            if (!inside.changing().isEmpty()) {
                said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_changing").withArg("read", said)
                    .withArg("folders", String.join(", ", inside.changing()));
            }
            if (inside.appDeletes()) {
                said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_app_deletes").withArg("read", said);
            }
        }
        // Who its folder itself is given to, where its declaration names one; a folder left as made says nothing.
        Owner owner = Owner.of(volume);
        if (owner != null) {
            said = HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_read_owner").withArg("read", said)
                .withArg("uid", String.valueOf(owner.uid())).withArg("gid", String.valueOf(owner.gid()));
        }
        return new RecordReadLines.Line("volume " + volume.get(InstanceVolumeModel.NAME),
            (code == null ? "" : code + ", ") + access.text(said));
    }

    /**
     * @return whether the volume's files are overwritten in place as it stands: its own mark, or its kind's preference
     *     where its area can have it; THE value its read's in_place states, agreeing with its folder line
     */
    public static boolean overwrittenInPlace(@NonNull Row volume, boolean prefers, @Nullable Row server) {
        return overwrittenInPlace(Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)), prefers,
            backendOf(volume, server));
    }

    /** @return the backend of the area the volume lies on, unchecked for an owner on no server */
    private static @NonNull VolumeBackend backendOf(@NonNull Row volume, @Nullable Row server) {
        StorageAreas.Area area = server == null ? null : StorageAreas.ofVolume(volume, server);
        return area == null ? VolumeBackend.UNCHECKED : area.kind();
    }

    /** @return the volume's use against its size limit, or that it has none, measured or not yet */
    public static @NonNull Microcopy useWords(@NonNull Row volume) {
        Long used = volume.get(InstanceVolumeModel.USED_BYTES);
        Long quota = volume.get(InstanceVolumeModel.QUOTA_BYTES);
        boolean limited = quota != null && quota > 0;
        if (used == null) {
            return limited ? HohenheimMicrocopy.INSTANCE_VOLUME.of("unmeasured_limited").withArg("quota", quota)
                : HohenheimMicrocopy.INSTANCE_VOLUME.of("unmeasured_unlimited");
        }
        return limited ? HohenheimMicrocopy.INSTANCE_VOLUME.of("usage_of").withArg("used", used).withArg("quota", quota)
            : HohenheimMicrocopy.INSTANCE_VOLUME.of("usage_unlimited").withArg("used", used);
    }

    /**
     * Refuses, before anything of the owner changes, a restore in place or a snapshot put back over its folders on
     * volume storage that snapshots but cannot put a folder back while its other snapshots stay
     * ({@link VolumeBackend#putsBackKeepingSnapshots}): ZFS's rollback and destroy would take the owner's later kept
     * snapshots and the restore's own way back with them, unsaid.
     *
     * AIDEV-NOTE: refused, not made sound with ZFS's own instruments: a clone promoted in the folder's place keeps
     * the later snapshots, but under the old dataset's new name, so every kept snapshot path (an app snapshot's, a
     * backup's hold) would move; that is a design of its own, not a repair (BUILD F36c).
     *
     * @throws Violations {@code volume_restore_in_place_unsound} naming the owner, its server and its storage
     */
    public static void requireRestorableInPlace(@NonNull Row owner, @NonNull String serverName) {
        Integer id = owner.get(InstanceModel.ID);
        if (id == null || declaredFor(id).isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        for (Row volume : declaredFor(id)) {
            VolumeBackend backend = StorageAreas.ofVolume(volume, server).kind();
            if (backend.supportsSnapshot() && !backend.putsBackKeepingSnapshots()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_restore_in_place_unsound")
                    .withArg("name", String.valueOf((Object) owner.get(InstanceModel.NAME)))
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
                    .withArg("backend", backend.label()));
            }
        }
    }

    /**
     * @throws Violations {@code volume_in_place_unsupported} naming the host and the area's kind when the area copies
     *                    every write, before anything is made on it
     */
    private static void requireInPlaceOn(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull String name) {
        VolumeBackend backend = area.kind();
        if (!backend.supportsOverwriteInPlace()) {
            throw Violations.ofField(InstanceVolumeModel.IN_PLACE.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("volume_in_place_unsupported")
                    .withArg("name", name)
                    .withArg("host", String.valueOf((Object) server.get(HostModel.NAME)))
                    .withArg("backend", backend.label()));
        }
    }

    /**
     * The bind mounts an owner's DECLARATIONS make, deriving nothing on the host.
     *
     * AIDEV-NOTE: THE one derivation of the mounted SET. {@link #mountsFor} materializes
     * exactly this map and a spec carries exactly this map, so the volumes a container
     * mounts and the directories the controller creates can never be two different sets --
     * which is precisely what the workspace kind's hardcoded single-entry bind map made
     * them until 2026-08-23 (declared, quota'd, listed in the Volumes tab, never mounted).
     *
     * @return host path -> container path, in declaration order
     */
    public static @NonNull Map<String, String> declaredMounts(int ownerInstanceId) {
        Map<String, String> mounts = new LinkedHashMap<>();
        Row server = serverOfOwner(ownerInstanceId);
        for (Row volume : declaredFor(ownerInstanceId)) {
            mountOf(mounts, volume, server);
        }
        return mounts;
    }

    /**
     * {@link #declaredMounts} of several owners at once, for a page asking whether each one's changes are live: their
     * folders in one read and their servers in one more, whatever their number.
     *
     * AIDEV-NOTE: a server its stored id no longer names reads as no server (the derived path), where the one-owner
     * form refuses: a page says what it can, a deploy refuses.
     *
     * @return per owner's id, its mounts in declaration order; empty for an owner declaring none
     */
    public static @NonNull Map<Integer, Map<String, String>> declaredMountsAmong(@NonNull Collection<Row> owners) {
        Map<Integer, Map<String, String>> mounts = new HashMap<>();
        if (owners.isEmpty()) {
            return mounts;
        }
        Map<Integer, Integer> hostOf = new HashMap<>();
        List<Integer> storedHosts = new ArrayList<>();
        for (Row owner : owners) {
            Integer id = owner.get(InstanceModel.ID);
            Integer host = owner.get(InstanceModel.HOST_ID);
            hostOf.put(id, host);
            storedHosts.add(host);
            mounts.put(id, new LinkedHashMap<>());
        }
        Map<Integer, Row> servers = HostModel.hostsByStoredId(storedHosts);
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.in(new ArrayList<>(hostOf.keySet())))
                .orderBy(InstanceVolumeModel.NAME, SortOrder.ASC).all()) {
            Integer owner = volume.get(InstanceVolumeModel.INSTANCE_ID);
            mountOf(mounts.get(owner), volume, servers.get(hostOf.get(owner)));
        }
        return mounts;
    }

    /**
     * The bind mounts a workload of an app carries: its own declared folders ({@link #declaredMounts}), then the
     * shared folders it holds a use of, refusing a container path two of them claim.
     *
     * AIDEV-NOTE: the shared folders are no declared volume of the app: their folder is made when the shared folder
     * is (SharedFolders), never by an app's materialise, so a move, backup or delete of the app never touches them;
     * this is the one place they join an app's mount map.
     *
     * @return host path -> container path, own folders first
     */
    public static @NonNull Map<String, String> workloadMounts(int ownerInstanceId) {
        Map<String, String> mounts = declaredMounts(ownerInstanceId);
        for (SharedFolders.Mount shared : SharedFolders.mountsOf(ownerInstanceId)) {
            addMount(mounts, shared.hostPath(), shared.containerPath());
        }
        return mounts;
    }

    /**
     * Add one bind to a mount map, refusing a container path another host directory claims.
     *
     * AIDEV-NOTE: one guard, deliberately not a validation framework. Two declarations at
     * the same container path used to be harmless because the second one was never mounted;
     * now that every declaration reaches the spec, the daemon gets two binds at one path and
     * answers with a create failure that names neither volume. Overlap and exclusivity
     * semantics remain separate work -- this refuses only the exact collision.
     *
     * @throws Violations {@code volume_container_path_conflict} naming both volumes
     */
    public static void addMount(@NonNull Map<String, String> mounts, @NonNull String hostPath,
                                @NonNull String containerPath) {
        for (Map.Entry<String, String> mounted : mounts.entrySet()) {
            if (containerPath.equals(mounted.getValue())
                    && !hostPath.equals(mounted.getKey())) {
                throw Violations.ofField(InstanceVolumeModel.CONTAINER_PATH.getName(),
                    containerPath, HohenheimMicrocopy.VIOLATIONS.of("volume_container_path_conflict")
                        .withArg("path", containerPath)
                        .withArg("first", PosixPaths.nameOf(mounted.getKey()))
                        .withArg("second", PosixPaths.nameOf(hostPath)));
            }
        }
        mounts.put(hostPath, containerPath);
    }

    /**
     * Create every declared volume of an owner on its host, apply the quotas, and hand back
     * the bind mounts a spec carries.
     *
     * @return host path -> container path, in declaration order
     * @throws Violations naming the backend when the host cannot deliver a volume
     */
    public static @NonNull Map<String, String> mountsFor(int ownerInstanceId,
                                                         @NonNull String serverName) {
        return mountsFor(ownerInstanceId, serverName, null);
    }

    /**
     * {@link #mountsFor(int, String)}, giving every created directory to a uid.
     *
     * @param ownerUid the host uid the workload runs as, or null to leave the directory
     *                 owned by the controller -- a workspace passes its derived uid, so
     *                 its home is writable by the only identity that ever runs in it
     */
    public static @NonNull Map<String, String> mountsFor(int ownerInstanceId,
                                                         @NonNull String serverName,
                                                         @Nullable Integer ownerUid) {
        return materializeAll(ownerInstanceId, serverName, ownerUid).mounts();
    }

    /**
     * The bind mounts of an owner's declared volumes, and the folders of them this materialise step made.
     *
     * @param mounts host path to container path, in declaration order
     * @param made   volume name to container path of each folder that was absent until now: its first use
     */
    public record Materialized(@NonNull Map<String, String> mounts, @NonNull Map<String, String> made) {
    }

    /**
     * {@link #mountsFor(int, String, Integer)}, telling which folders were made just now.
     *
     * @throws Violations naming the backend when the host cannot deliver a volume
     */
    public static @NonNull Materialized materializeAll(int ownerInstanceId, @NonNull String serverName,
                                                       @Nullable Integer ownerUid) {

        Map<String, String> mounts = new LinkedHashMap<>();
        Map<String, Located> rows = new LinkedHashMap<>();
        Map<String, String> made = new LinkedHashMap<>();
        Row server = requireHost(serverName);

        // The SET is derived FIRST, and refuses as a whole: a conflicting declaration must
        // not be discovered halfway through creating directories on the host.
        for (Row volume : declaredFor(ownerInstanceId)) {
            Located located = mountOf(mounts, volume, server);
            if (located != null) {
                rows.put(located.hostPath(), located);
            }
        }

        if (mounts.isEmpty()) {
            return new Materialized(mounts, made);
        }

        AreaOperations operations = new AreaOperations(server);
        for (Located located : rows.values()) {
            if (Boolean.TRUE.equals(located.volume().get(InstanceVolumeModel.IN_PLACE))) {
                // Refused before any folder is made: a folder made copy-on-write could not be made in place after.
                requireInPlaceOn(server, located.area(), located.name());
            }
        }
        Row owner = Models.get(InstanceModel.class).findById(ownerInstanceId);
        InstanceKindHandler handler = owner == null ? null : InstanceKinds.handlerOf(owner);
        boolean prefers = handler != null && handler.volumesOverwrittenInPlace();

        Map<String, Located> madeAt = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, Located> mounted : rows.entrySet()) {
                String hostPath = mounted.getKey();
                Located located = mounted.getValue();
                Row volume = located.volume();
                if (materialize(operations.of(located), hostPath, volume.get(InstanceVolumeModel.QUOTA_BYTES), false,
                        ownerUid, Owner.of(volume), overwrittenInPlace(
                            Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)),
                            prefers, located.area().kind()), located.name(), server)) {
                    made.put(located.name(), mounts.get(hostPath));
                    madeAt.put(located.name(), located);
                }
                // The stored host path is EVIDENCE (see InstanceVolumeModel): re-stamp it so a
                // changed data_path shows up as a rewritten row rather than as a mount nobody
                // can find the directory of.
                if (volume.setIfChanged(InstanceVolumeModel.HOST_PATH, hostPath)) {
                    Models.get(InstanceVolumeModel.class).save(volume);
                }
            }
        } catch (RuntimeException failed) {
            // A folder this step made holds nothing yet: it goes again, so the next deploy makes it anew and gives it
            // its first use then, instead of finding it there and never filling it.
            for (Located located : madeAt.values()) {
                try {
                    operations.of(located).destroy(located.hostPath());
                } catch (RuntimeException kept) {
                    failed.addSuppressed(kept);
                }
            }
            throw failed;
        }

        return new Materialized(mounts, made);
    }

    /**
     * Take a pre-deploy snapshot of every declared volume that is kept; one not kept is left as it is.
     *
     * @return each kept volume's snapshot, in declaration order; its used bytes 0, not measured
     * @throws Violations when the owner keeps volumes and the host cannot snapshot --
     *         a deploy that believes it snapshotted is worse than one that refused
     */
    public static @NonNull List<Held.Kept> snapshotAll(int ownerInstanceId,
                                                       @NonNull String serverName,
                                                       @NonNull String label) {

        List<Row> declared = keptFor(ownerInstanceId);
        List<Held.Kept> snapshots = new ArrayList<>();

        if (declared.isEmpty()) {
            return snapshots;
        }

        Row server = requireHost(serverName);
        List<Located> located = new ArrayList<>();
        for (Row volume : declared) {
            if (volume.get(InstanceVolumeModel.NAME) != null) {
                located.add(locate(volume, server));
            }
        }
        requireInstantSnapshots(server, located);

        AreaOperations operations = new AreaOperations(server);
        for (Located volume : located) {
            String containerPath = volume.volume().get(InstanceVolumeModel.CONTAINER_PATH);
            snapshots.add(new Held.Kept(volume.name(), containerPath == null ? "" : containerPath,
                operations.of(volume).snapshot(volume.hostPath(), label), 0));
        }

        return snapshots;
    }

    /**
     * The entries found where the release copies of one kept folder lie ({@link VolumeOperations#copies}).
     *
     * @param copies null when they could not be read
     * @param unread why they could not be read, null when they were
     */
    public record FolderCopies(@NonNull Row volume, @Nullable List<VolumeOperations.FoundCopy> copies,
                               @Nullable String unread) {
    }

    /**
     * Reads, without changing anything, what lies where the release copies of each kept folder of an owner are put on
     * its server, each folder on its own area; a folder whose place could not be read is "not known", with why.
     *
     * AIDEV-NOTE: a release copy is only ever taken by {@link #snapshotAll}, which refuses a folder on an area whose
     * kind takes no instant snapshot ({@link VolumeBackend#supportsSnapshot}): such a folder has none, established by
     * its kind without asking its server (2026-12-20, Gobelijn's kept folder on its XFS area, "not read" every night).
     * What else lies beside it there (a backup's held copy) is not a release's, and never this reader's to judge.
     *
     * @throws Violations {@code volume_host_unknown} for a server that is not inventoried
     */
    public static @NonNull List<FolderCopies> copiesOf(int ownerInstanceId, @NonNull String serverName) {
        List<FolderCopies> found = new ArrayList<>();
        List<Row> declared = keptFor(ownerInstanceId);
        if (declared.isEmpty()) {
            return found;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Row volume : declared) {
            if (volume.get(InstanceVolumeModel.NAME) == null) {
                continue;
            }
            try {
                Located located = locate(volume, server);
                found.add(new FolderCopies(volume, located.area().kind().supportsSnapshot()
                    ? operations.of(located).copies(located.hostPath()) : List.of(), null));
            } catch (RuntimeException unread) {
                found.add(new FolderCopies(volume, null, HohenheimViolations.reasonOf(unread)));
            }
        }
        return found;
    }

    /**
     * Establishes, without changing anything, that each named folder's copy lies on the owner's server where its kind
     * puts the copies of that folder, as the entry its snapshot makes: what a restore asks of every copy before
     * anything of the owner stops.
     *
     * @param copies folder name to the host path of its copy
     * @throws Violations {@code snapshot_copy_unread} for a place that could not be looked at, {@code snapshot_missing}
     *                    for a copy that is not there as such an entry
     */
    public static void requireCopiesThere(int ownerInstanceId, @NonNull String serverName,
                                          @NonNull Map<String, String> copies, @NonNull Row owner) {
        if (copies.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Map.Entry<String, String> copy : copies.entrySet()) {
            Located located = locate(requireDeclared(ownerInstanceId, copy.getKey()), server);
            List<VolumeOperations.FoundCopy> found;
            try {
                found = operations.of(located).copies(located.hostPath());
            } catch (RuntimeException unread) {
                Blast.log("VOLUMES: could not read the copies of folder", copy.getKey(), "of", ownerInstanceId, "-",
                    unread.getMessage());
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_copy_unread", owner, null)
                    .withArg("volume", copy.getKey()).withArg("copy", copy.getValue()));
            }
            if (found.stream().noneMatch(entry -> entry.made() && entry.path().equals(copy.getValue()))) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("snapshot_missing", owner, null)
                    .withArg("snapshot", copy.getValue()));
            }
        }
    }

    /**
     * One folder as read back after its put back.
     *
     * @param present   whether it is there; null where this controller could not tell
     * @param bytes     what it references, -1 not read
     * @param copyBytes what its copy references, -1 not read
     */
    public record FolderRead(@NonNull String name, @Nullable Boolean present, long bytes, long copyBytes) {

        /** @return what was read, in words: the same bytes as its copy, other bytes, or nothing read */
        public @NonNull Microcopy words() {
            if (this.bytes >= 0 && this.copyBytes >= 0) {
                return HohenheimMicrocopy.INSTANCE_SNAPSHOT.of(this.bytes == this.copyBytes ? "app_restored_folder_same"
                    : "app_restored_folder_differs").withArg("folder", this.name)
                    .withArg("bytes", ByteUnit.BYTE.bytes(this.bytes))
                    .withArg("copy", ByteUnit.BYTE.bytes(this.copyBytes));
            }
            return HohenheimMicrocopy.INSTANCE_SNAPSHOT.of(Boolean.TRUE.equals(this.present)
                ? "app_restored_folder_unread" : "app_restored_folder_untold").withArg("folder", this.name);
        }
    }

    /**
     * Reads each named folder of the owner back after its put back: whether it is there, and what it and its copy
     * reference as the filesystem counts them; never changes anything, never throws for a read that fails.
     *
     * @param copies folder name to the host path of the copy it was put back from
     */
    public static @NonNull List<FolderRead> readBack(int ownerInstanceId, @NonNull String serverName,
                                                     @NonNull Map<String, String> copies) {
        List<FolderRead> read = new ArrayList<>();
        if (copies.isEmpty()) {
            return read;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Map.Entry<String, String> copy : copies.entrySet()) {
            Boolean present = null;
            long bytes = -1;
            long copyBytes = -1;
            try {
                Located located = locate(requireDeclared(ownerInstanceId, copy.getKey()), server);
                VolumeOperations onArea = operations.of(located);
                present = onArea.present(located.hostPath());
                bytes = onArea.usage(located.hostPath());
                VolumeOperations.CopyRoom room = onArea.copyRoom(copy.getValue());
                copyBytes = room == null ? -1 : room.referenced();
            } catch (RuntimeException unread) {
                Blast.log("VOLUMES: could not read folder", copy.getKey(), "of", ownerInstanceId, "back -",
                    unread.getMessage());
            }
            read.add(new FolderRead(copy.getKey(), present, bytes, copyBytes));
        }
        return read;
    }

    /**
     * What one copy in a server's snapshot tree holds, as its filesystem counts it without walking a file.
     *
     * @return null where its kind or its server cannot say
     */
    public static VolumeOperations.@Nullable CopyRoom copyRoom(@NonNull String serverName, @NonNull String copyPath) {
        try {
            return new AreaOperations(requireHost(serverName)).ofPath(copyPath).copyRoom(copyPath);
        } catch (RuntimeException unread) {
            Blast.log("VOLUMES: could not count copy", copyPath, "on", serverName, "-", unread.getMessage());
            return null;
        }
    }

    /**
     * Measures copies of one folder on one area together ({@link VolumeOperations#copiesApart}).
     *
     * @param copyPaths the copies, oldest first, two at least
     * @return the bytes each but the last holds that no later one does, null where its kind or its server cannot say
     */
    static @Nullable List<Long> copiesApart(@NonNull String serverName, @NonNull List<String> copyPaths) {
        try {
            return new AreaOperations(requireHost(serverName)).ofPath(copyPaths.getFirst()).copiesApart(copyPaths);
        } catch (RuntimeException unread) {
            Blast.log("VOLUMES: could not compare copies", copyPaths, "on", serverName, "-", unread.getMessage());
            return null;
        }
    }

    /** @return the storage area of that server a copy lies on, by its path; the server's areas are read once */
    static @NonNull Function<String, StorageAreas.Area> areasOfCopies(@NonNull Row server) {
        return new AreaOperations(server)::areaOf;
    }

    /**
     * Refuses, before anything is unpacked or stops, archives the areas of their folders cannot hold beside them: per
     * area, what is unpacked there and the reserve against its free room.
     *
     * @param bytes   folder name to the bytes its unpack writes at most (its archive's size)
     * @param reserve what stays free on an area afterwards
     * @throws Violations {@code volume_unpack_no_room} naming the folders, what they need and what is free, or
     *                    {@code volume_unpack_room_unknown} when an area's free room could not be read
     */
    public static void requireRoomBeside(int ownerInstanceId, @NonNull String serverName,
                                         @NonNull Map<String, Long> bytes, long reserve) {
        if (bytes.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        Map<String, List<String>> foldersByRoot = new LinkedHashMap<>();
        Map<String, Long> neededByRoot = new LinkedHashMap<>();
        Map<String, Located> anyByRoot = new LinkedHashMap<>();
        for (Map.Entry<String, Long> folder : bytes.entrySet()) {
            Located located = locate(requireDeclared(ownerInstanceId, folder.getKey()), server);
            String root = PosixPaths.parentOf(PosixPaths.parentOf(located.hostPath()));
            foldersByRoot.computeIfAbsent(root, key -> new ArrayList<>()).add(folder.getKey());
            neededByRoot.merge(root, Math.max(0, folder.getValue()), Math::addExact);
            anyByRoot.putIfAbsent(root, located);
        }
        for (Map.Entry<String, Long> root : neededByRoot.entrySet()) {
            Located located = anyByRoot.get(root.getKey());
            String folders = String.join(", ", foldersByRoot.get(root.getKey()));
            // Of the area, never of the folder: the folder of an app that runs as its own user is closed to this
            // controller, and one with a size limit would answer with that where the kind counts per folder.
            long free = operations.of(located).availableBytes(root.getKey());
            if (free < 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unpack_room_unknown")
                    .withArg("folders", folders).withArg("root", root.getKey()));
            }
            long needed = Math.addExact(root.getValue(), reserve);
            if (needed > free) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unpack_no_room")
                    .withArg("folders", folders).withArg("root", root.getKey()).withArg("needed", needed)
                    .withArg("reserve", reserve).withArg("free", free));
            }
        }
    }

    /** A line of an in-place restore's journal: the writable folder an unpack makes, "unpacking NAME PATH". */
    static final String UNPACKING = "unpacking";

    /** A line of an in-place restore's journal: the read-only copy of such an unpack, "unpacked NAME PATH". */
    static final String UNPACKED = "unpacked";

    /**
     * {@link #UNPACKING} of a folder on another server than its owner's (a folder the app owns), "unpacking-on NAME
     * SERVER PATH": the server is journaled, so a settle removes it there.
     */
    static final String UNPACKING_ON = "unpacking-on";

    /** {@link #UNPACKED} of such a folder, "unpacked-on NAME SERVER PATH". */
    static final String UNPACKED_ON = "unpacked-on";

    /**
     * Unpacks each named folder's archive beside it and keeps what it unpacked as a read-only copy where the folder's
     * copies lie ({@link VolumeOperations#copies}), as a release's copy of it lies: what an in-place restore of a
     * backup puts the folder back from (ApplicationFolderRestore.putBack). Nothing of the folder itself changes.
     *
     * AIDEV-NOTE: the unpack lands in a writable folder of its own beside the folder ({@code <name>@unpack-<stamp>}),
     * on the same filesystem, so the copy taken of it and the folder's put back from that copy write no second copy
     * of the files; the writable folder goes once its copy stands. One already standing under that name is refused,
     * never removed: it is nothing this call made. A failure removes what this call made, and says why.
     *
     * AIDEV-NOTE: each such folder and its copy is a line of the owner's restore journal ({@link #UNPACKING},
     * {@link #UNPACKED}, at places their names alone fix) BEFORE it is made, so the caller records the restore first
     * (InstanceSnapshots.beginRestore) and a restart in between removes them (ApplicationFolderRestore
     * .settleInterrupted, {@link #removeUnpacked}); before RB2 a crash left them beside the folders for good.
     *
     * @param tars folder name to the tar of its content, as a backup archives a held folder
     * @return folder name to the host path of its copy; the caller deletes them ({@link #deleteSnapshots})
     * @throws Violations {@code volume_unknown} for an undeclared folder, checked before anything is made,
     *                    {@code volume_unpack_standing}, or naming the backend when the host could not make, fill or
     *                    copy one
     */
    public static @NonNull Map<String, String> unpackBeside(int ownerInstanceId, @NonNull String serverName,
                                                            @NonNull Map<String, Path> tars) {
        return unpackBeside(ownerInstanceId, serverName, tars.keySet(), fromTars(tars, null));
    }

    /**
     * Fills an empty folder of an owner with one archived folder's content: from a tar, or from a Borg archive by a
     * helper writing it (BorgRestores.filler).
     */
    @FunctionalInterface
    public interface Filler {

        /**
         * Fills the folder {@code hostPath}, made empty, with the content of the archived folder {@code name}.
         *
         * @throws Violations naming why it is not filled whole; what it wrote is the caller's to remove
         */
        void fill(@NonNull String name, @NonNull String hostPath, @NonNull VolumeOperations onArea);
    }

    /** @return the filler of folders from their tars, each entry given to {@code ownerUid} when one is named */
    private static @NonNull Filler fromTars(@NonNull Map<String, Path> tars, @Nullable Integer ownerUid) {
        return (name, hostPath, onArea) -> onArea.restore(hostPath, Objects.requireNonNull(tars.get(name),
            "a tar of each named folder"), ownerUid, false);
    }

    /**
     * {@link #unpackBeside(int, String, Map)}, each named folder filled by {@code filler}.
     *
     * @param names the archived folders to unpack, each a declared folder of the owner
     */
    public static @NonNull Map<String, String> unpackBeside(int ownerInstanceId, @NonNull String serverName,
                                                            @NonNull Collection<String> names,
                                                            @NonNull Filler filler) {
        Map<String, String> copies = new LinkedHashMap<>();
        if (names.isEmpty()) {
            return copies;
        }
        Row server = requireHost(serverName);
        Map<String, Located> located = new LinkedHashMap<>();
        for (String name : names) {
            located.put(name, locate(requireDeclared(ownerInstanceId, name), server));
        }
        AreaOperations operations = new AreaOperations(server);
        String stamp = Now.instant().toString().replace(':', '-').replace('.', '-');
        try {
            for (String name : names) {
                Located folder = located.get(name);
                copies.put(name, fillBeside(ownerInstanceId, null, name, folder.hostPath() + "@unpack-" + stamp,
                    operations.of(folder), filler, null));
            }
        } catch (RuntimeException failed) {
            for (String copy : copies.values()) {
                try {
                    operations.ofPath(copy).deleteSnapshot(copy);
                } catch (RuntimeException kept) {
                    failed.addSuppressed(kept);
                }
            }
            throw failed;
        }
        return copies;
    }

    /**
     * Makes {@code unpacked} empty beside a folder, fills it and keeps what it holds as a read-only copy where the
     * folder's copies lie; the writable folder goes on every way out. Each is a line of the owner's restore journal
     * before it exists (the class of {@link #unpackBeside}).
     *
     * @param serverName the folder's server when it is not the owner's (journaled with it), null for the owner's
     * @param prepare    what the empty folder is given before it is filled (a size limit), null for nothing
     * @return the host path of the copy
     * @throws Violations {@code volume_unpack_standing} for a folder standing under that name, or the filler's or
     *                    backend's own; what this made is removed then
     */
    static @NonNull String fillBeside(int ownerInstanceId, @Nullable String serverName, @NonNull String name,
                                      @NonNull String unpacked, @NonNull VolumeOperations onArea,
                                      @NonNull Filler filler, @Nullable Consumer<String> prepare) {
        String[] making = journaled(serverName == null ? UNPACKING : UNPACKING_ON, name, serverName, unpacked);
        RecordJournal.append(ownerInstanceId, InstanceModel.RESTORE_MADE, making[0],
            Arrays.copyOfRange(making, 1, making.length));
        if (!onArea.create(unpacked)) {
            // Not this call's: it leaves the journal before anything could remove it.
            RecordJournal.withdraw(ownerInstanceId, InstanceModel.RESTORE_MADE, making[0],
                Arrays.copyOfRange(making, 1, making.length));
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unpack_standing")
                .withArg("folder", name).withArg("path", unpacked));
        }
        try {
            if (prepare != null) {
                prepare.accept(unpacked);
            }
            filler.fill(name, unpacked, onArea);
            String copy = onArea.holdPath(unpacked, UNPACKED);
            String[] kept = journaled(serverName == null ? UNPACKED : UNPACKED_ON, name, serverName, copy);
            RecordJournal.append(ownerInstanceId, InstanceModel.RESTORE_MADE, kept[0],
                Arrays.copyOfRange(kept, 1, kept.length));
            return onArea.hold(unpacked, UNPACKED);
        } finally {
            try {
                onArea.destroy(unpacked);
            } catch (RuntimeException left) {
                Blast.log("VOLUMES: could not remove the unpacked folder", unpacked, "-", left.getMessage());
            }
        }
    }

    /** @return a journal line's kind and values; the path last, as it may hold spaces */
    private static @NonNull String[] journaled(@NonNull String kind, @NonNull String name,
                                               @Nullable String serverName, @NonNull String path) {
        return serverName == null ? new String[]{kind, name, path} : new String[]{kind, name, serverName, path};
    }

    /**
     * Removes what an interrupted in-place restore's journal names as unpacked beside its folders ({@link #UNPACKING},
     * {@link #UNPACKED}, and their {@code -on} forms on a folder's own server): copies of a backup's archive, never a
     * folder's content nor its way back.
     *
     * @return the lines of what could not be removed (one a restart cut off before it was made included), each as it
     *         outlives the restore (InstanceSnapshots.LEFT_STUCK) and logged
     */
    static @NonNull List<String> removeUnpacked(int ownerInstanceId, @NonNull String serverName,
                                                @Nullable String journal) {
        List<String> left = new ArrayList<>();
        // Per line: its server, its path, whether it is a copy (a snapshot) or the writable folder, and the line.
        List<String[]> made = new ArrayList<>();
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            boolean on = UNPACKING_ON.equals(line.kind()) || UNPACKED_ON.equals(line.kind());
            boolean copy = UNPACKED.equals(line.kind()) || UNPACKED_ON.equals(line.kind());
            if (!on && !copy && !UNPACKING.equals(line.kind())) {
                continue;
            }
            List<String> values = line.values(on ? 3 : 2);
            if (values.size() != (on ? 3 : 2)) {
                continue;
            }
            made.add(new String[]{on ? values.get(1) : serverName, values.getLast(), String.valueOf(copy),
                line.toString()});
        }
        Map<String, AreaOperations> servers = new LinkedHashMap<>();
        for (String[] each : made) {
            if (servers.containsKey(each[0])) {
                continue;
            }
            // A writer a restart left filling one (a Borg extract goes on without its process) is ended first:
            // nothing is removed while something still writes there.
            if (!BorgHelper.endRestores(each[0], ownerInstanceId)) {
                Blast.log("VOLUMES: a writer of what an interrupted restore of", ownerInstanceId, "unpacked on",
                    each[0], "could not be ended; removed anyway");
            }
            servers.put(each[0], new AreaOperations(requireHost(each[0])));
        }
        for (String[] each : made) {
            String path = each[1];
            try {
                VolumeOperations onArea = servers.get(each[0]).ofPath(path);
                if (Boolean.parseBoolean(each[2])) {
                    onArea.deleteSnapshot(path);
                } else {
                    onArea.destroy(path);
                }
            } catch (RuntimeException notRemoved) {
                // One established absent (a cut-off unpack never made it, or it went behind our back) is gone.
                if (servers.get(each[0]).absent(path)) {
                    Blast.log("VOLUMES: what an interrupted restore unpacked at", path, "is not there; taken as gone");
                    continue;
                }
                left.add(InstanceSnapshots.LEFT_STUCK + " " + each[3]);
                Blast.log("VOLUMES: could not remove", path, "an interrupted restore unpacked (or never made) -",
                    notRemoved.getMessage());
            }
        }
        return left;
    }

    /**
     * Removes the copies an in-place restore unpacked beside an app's folders on its own server, each alone; one that
     * could not be removed and is established absent is gone.
     *
     * @param copies folder name to the host path of its copy, as {@link #unpackBeside} answers
     * @return the lines of those it could not remove, each the restore's own line as it outlives the restore
     *         (InstanceSnapshots.LEFT_STUCK), and logged
     */
    static @NonNull List<String> removeUnpackedCopies(@NonNull String serverName,
                                                      @NonNull Map<String, String> copies) {
        List<String> left = new ArrayList<>();
        copies.forEach((name, path) -> {
            try {
                deleteSnapshots(serverName, List.of(path));
            } catch (RuntimeException notRemoved) {
                if (absentOn(serverName, path)) {
                    Blast.log("VOLUMES: the copy", path, "a restore unpacked is not there; taken as gone");
                    return;
                }
                left.add(String.join(" ", InstanceSnapshots.LEFT_STUCK, UNPACKED, name, path));
                Blast.log("VOLUMES: could not remove", path, "a restore unpacked -", notRemoved.getMessage());
            }
        });
        return left;
    }

    /** @return whether a path on the server is established absent ({@link AreaOperations#absent}) */
    private static boolean absentOn(@NonNull String serverName, @NonNull String path) {
        try {
            return new AreaOperations(requireHost(serverName)).absent(path);
        } catch (RuntimeException unknown) {
            Blast.log("VOLUMES: whether", path, "is on", serverName, "is not known -", unknown.getMessage());
            return false;
        }
    }

    /**
     * Refuses, before anything changes, a running owner's snapshot of kept folders on an area whose kind takes none
     * ({@link VolumeBackend#supportsSnapshot}): a deploy's pre-snapshot or an app's kept snapshot.
     *
     * @throws Violations {@code volume_no_snapshot_support} naming the server, the folder's area and its kind
     */
    private static void requireInstantSnapshots(@NonNull Row server, @NonNull List<Located> volumes) {
        for (Located volume : volumes) {
            if (!volume.area().kind().supportsSnapshot()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_no_snapshot_support")
                    .withArg("name", String.valueOf((Object) server.get(HostModel.NAME)))
                    .withArg("volume", volume.name()).withArg("area", volume.area().words())
                    .withArg("backend", volume.area().kind().label()));
            }
        }
    }

    /**
     * Refuses, before anything changes, a release's snapshot or a kept snapshot of an owner with a kept folder on an
     * area whose kind takes no instant snapshot: it can only be held still by a copy while the owner is stopped, which
     * neither is; a folder not kept is in neither.
     *
     * @throws Violations {@code volume_no_snapshot_support} naming the folder, its area and its kind
     */
    public static void requireInstantSnapshots(int ownerInstanceId, @NonNull String serverName) {
        List<Row> declared = keptFor(ownerInstanceId);
        if (declared.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        List<Located> located = new ArrayList<>();
        for (Row volume : declared) {
            if (volume.get(InstanceVolumeModel.NAME) != null) {
                located.add(locate(volume, server));
            }
        }
        requireInstantSnapshots(server, located);
    }

    /**
     * @return whether every kept folder of the owner lives on an area whose kind takes an instant snapshot of a running
     *         folder; false: a backup holds it still by stopping the owner and copying (SnapshotInstant)
     */
    public static boolean snapshotsInstantly(int ownerInstanceId, @NonNull String serverName) {
        List<Row> declared = keptFor(ownerInstanceId);
        return declared.isEmpty() || firstCopied(declared, requireHost(serverName)) == null;
    }

    /** A kept folder whose area takes no instant snapshot, so its owner stands stopped while it is copied. */
    record CopiedFolder(@NonNull String name, StorageAreas.@NonNull Area area) {

        /** @return {@code words} naming the folder, its area and that area's kind */
        @NonNull Microcopy in(@NonNull Microcopy words) {
            return words.withArg("volume", this.name).withArg("area", this.area.words())
                .withArg("backend", this.area.kind().label());
        }
    }

    /** @return the first kept one of an owner's folders whose area takes no instant snapshot, null when all do */
    static @Nullable CopiedFolder firstCopied(@NonNull Collection<Row> volumes, @NonNull Row server) {
        for (Row volume : volumes) {
            if (heldByCopies(volume)) {
                StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
                if (!area.kind().supportsSnapshot()) {
                    return new CopiedFolder(String.valueOf((Object) volume.get(InstanceVolumeModel.NAME)), area);
                }
            }
        }
        return null;
    }

    /**
     * One declared volume's contents, captured for a backup or a move.
     *
     * @param inPlace whether its files are overwritten in place, which its folder is made with again
     * @param managed whether Hohenheim alone writes it ({@link #markManaged})
     * @param file    the tar of its contents, numeric owners kept
     */
    public record Archived(@NonNull String name, @NonNull String containerPath, @Nullable Long quotaBytes,
                           boolean exclusive, boolean inPlace, boolean managed, @NonNull Path file, long size) {

        /** @return the volume's contents as captured: its declaration from its row, its payload {@code file} */
        public static @NonNull Archived of(@NonNull Row volume, @NonNull Path file, long size) {
            return new Archived(volume.get(InstanceVolumeModel.NAME), volume.get(InstanceVolumeModel.CONTAINER_PATH),
                volume.get(InstanceVolumeModel.QUOTA_BYTES),
                Boolean.TRUE.equals(volume.get(InstanceVolumeModel.EXCLUSIVE)),
                Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)),
                Boolean.TRUE.equals(volume.get(InstanceVolumeModel.MANAGED)), file, size);
        }
    }

    /**
     * Capture every kept volume of an owner on its host into {@code directory}, files named by position so no
     * volume name reaches a path; each read from a snapshot taken for it, so the owner may run. A volume not kept
     * arrives empty: its declaration travels with the owner's row, never its files.
     *
     * @throws Violations naming the volume the host could not snapshot or read
     */
    public static @NonNull List<Archived> archiveAll(int ownerInstanceId, @NonNull String serverName,
                                                     @NonNull Path directory, long maxBytesPerVolume) {
        try (Held held = hold(ownerInstanceId, serverName)) {
            return held.archive(directory, maxBytesPerVolume);
        }
    }

    /**
     * Snapshot every kept volume of an owner on its host at one instant, read-only: what a backup or a snapshot
     * holds still for ({@link SnapshotPause}) and archives once the owner runs again. A volume not kept is not held.
     *
     * @throws Violations naming the volume the host could not snapshot; the snapshots taken before it are removed
     */
    public static @NonNull Held hold(int ownerInstanceId, @NonNull String serverName) {
        return hold(ownerInstanceId, serverName, "backup");
    }

    /** {@link #hold(int, String)}, its snapshots named by {@code label}. */
    public static @NonNull Held hold(int ownerInstanceId, @NonNull String serverName, @NonNull String label) {
        List<Row> declared = new ArrayList<>();
        for (Row volume : keptFor(ownerInstanceId)) {
            String containerPath = volume.get(InstanceVolumeModel.CONTAINER_PATH);
            if (volume.get(InstanceVolumeModel.NAME) != null && containerPath != null && !containerPath.isBlank()) {
                declared.add(volume);
            }
        }
        Held held = new Held();
        if (declared.isEmpty()) {
            return held;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        try {
            for (Row volume : declared) {
                Located located = locate(volume, server);
                held.take(volume, located.hostPath(), operations.of(located), label);
            }
        } catch (RuntimeException failed) {
            held.close();
            throw failed;
        }
        return held;
    }

    /**
     * Directories of the host's volume storage as one instant left each: read-only snapshots, archived after they were
     * taken and removed on close, whatever the archive did. Every declared volume of an owner ({@link #hold}), or the
     * folders an app owns (SharedFolders.holdOwned): one snapshot and archive mechanism for both.
     */
    public static final class Held implements AutoCloseable {

        /** One held directory: its row, its read-only copy's host path and the operations of the area it lies on. */
        private record Copy(@NonNull Row volume, @NonNull String path, @NonNull VolumeOperations operations) {
        }

        /** Each directory's copy, in the order they were held. */
        private final List<Copy> snapshots = new ArrayList<>();

        /** What each declared volume's payload is named by, its position (from 1) and {@code .tar} following. */
        static final String VOLUME_PREFIX = "host-volume-";

        Held() {
        }

        /**
         * Snapshots one directory read-only and holds it beside the others.
         *
         * @param row the row the directory is read for, handed back by {@link #read}
         */
        void take(@NonNull Row row, @NonNull String hostPath, @NonNull VolumeOperations operations,
                  @NonNull String label) {
            this.snapshots.add(new Copy(row, operations.snapshot(hostPath, label), operations));
        }

        /**
         * Holds each planned directory at the place its label alone fixes ({@link VolumeOperations#hold}), in order;
         * one that fails leaves those taken before it held, for the caller's close.
         */
        public void takePlanned(@NonNull List<Planned> planned) {
            for (Planned one : planned) {
                one.operations().hold(one.hostPath(), one.label());
                this.snapshots.add(new Copy(one.row(), one.copyPath(), one.operations()));
            }
        }

        /** @return each held directory's row and its read-only copy's host path, in the order they were held */
        public @NonNull List<Map.Entry<Row, String>> copies() {
            List<Map.Entry<Row, String>> copies = new ArrayList<>();
            for (Copy held : this.snapshots) {
                copies.add(Map.entry(held.volume(), held.path()));
            }
            return copies;
        }

        /** @return whether no directory was snapshotted: the owner declares none */
        public boolean isEmpty() {
            return this.snapshots.isEmpty();
        }

        /**
         * @return each snapshot's contents as a tar in {@code directory}, files named by position
         * @throws Violations naming the volume the host could not read
         */
        public @NonNull List<Archived> archive(@NonNull Path directory, long maxBytesPerVolume) {
            List<Archived> archived = new ArrayList<>();
            for (Read read : this.read(directory, VOLUME_PREFIX, maxBytesPerVolume, (volume, failed) -> failed)) {
                archived.add(Archived.of(read.row(), read.file(), read.size()));
            }
            return archived;
        }

        /**
         * @return each held volume as a payload its archive reads from the snapshot as it is written, named as
         *         {@link #archive} names its tar, each bounded by {@code maxBytesPerVolume}
         * @throws Violations from the archive's writing, naming the volume the host could not read
         */
        public @NonNull List<Stream> volumeStreams(long maxBytesPerVolume) {
            return this.streams(VOLUME_PREFIX, maxBytesPerVolume, (volume, failed) -> failed);
        }

        /** One held directory read: the row it was held for and the tar of its snapshot. */
        public record Read(@NonNull Row row, @NonNull Path file, long size) {
        }

        /** One held directory to be read straight into an archive: its row, its payload's file name, its reader. */
        public record Stream(@NonNull Row row, @NonNull String file, BackupArchive.@NonNull Source source) {
        }

        /**
         * @param prefix what each payload's name starts with, its position (from 1) and {@code .tar} following, as
         *               {@link #read} names its tars
         * @param failed what the archive's writing throws for the row whose snapshot the host could not read
         * @return each snapshot as a payload read when its archive writes it, in the order they were held; a snapshot
         *         is read only while this stays open
         */
        @NonNull List<Stream> streams(@NonNull String prefix, long maxBytesPerDirectory,
                                      @NonNull BiFunction<Row, RuntimeException, RuntimeException> failed) {
            List<Stream> streams = new ArrayList<>();
            for (Copy held : this.snapshots) {
                streams.add(new Stream(held.volume(), prefix + (streams.size() + 1) + ".tar", out -> {
                    try {
                        held.operations().archive(held.path(), out, maxBytesPerDirectory);
                    } catch (RuntimeException unread) {
                        throw failed.apply(held.volume(), unread);
                    }
                }));
            }
            return streams;
        }

        /**
         * @param prefix what each tar's name starts with, its position (from 1) and {@code .tar} following
         * @param failed what is thrown for the row whose snapshot the host could not read, given why
         * @return each snapshot's contents as a tar in {@code directory}, in the order they were held
         */
        @NonNull List<Read> read(@NonNull Path directory, @NonNull String prefix, long maxBytesPerDirectory,
                                 @NonNull BiFunction<Row, RuntimeException, RuntimeException> failed) {
            List<Read> read = new ArrayList<>();
            for (Copy held : this.snapshots) {
                Path file = directory.resolve(prefix + (read.size() + 1) + ".tar");
                long size;
                try {
                    size = held.operations().archive(held.path(), file, maxBytesPerDirectory);
                } catch (RuntimeException unread) {
                    throw failed.apply(held.volume(), unread);
                }
                read.add(new Read(held.volume(), file, size));
            }
            return read;
        }

        /** One held volume's kept snapshot: what an app snapshot holds instead of a copy of its files. */
        public record Kept(@NonNull String name, @NonNull String containerPath, @NonNull String snapshotPath,
                           long usedBytes) {
        }

        /**
         * Hands the snapshots over to the caller, who keeps them as they are (an app snapshot): close removes none of
         * them after this.
         *
         * @return each volume's snapshot, in declaration order; its used bytes as the host counts them, 0 unknown
         */
        public @NonNull List<Kept> keep() {
            List<Kept> kept = new ArrayList<>();
            for (Copy held : this.snapshots) {
                Row volume = held.volume();
                long used = held.operations().usage(held.path());
                kept.add(new Kept(volume.get(InstanceVolumeModel.NAME), volume.get(InstanceVolumeModel.CONTAINER_PATH),
                    held.path(), Math.max(0, used)));
            }
            this.snapshots.clear();
            return kept;
        }

        /** Removes the snapshots; one the host could not remove is logged, never thrown over the work's outcome. */
        @Override
        public void close() {
            for (Copy held : this.snapshots) {
                try {
                    held.operations().deleteSnapshot(held.path());
                } catch (RuntimeException cleanupFailed) {
                    Blast.log("VOLUMES: could not remove the backup snapshot", held.path(), "-",
                        cleanupFailed.getMessage());
                }
            }
            this.snapshots.clear();
        }
    }

    /**
     * One directory to be held at the place its label fixes, known before it is taken, so an operation journals the
     * copy's path first and a process killed in between leaves no copy its next boot cannot name.
     *
     * @param row      the volume's or the folder's row
     * @param hostPath the directory itself
     * @param copyPath where its copy lies once taken ({@link VolumeOperations#holdPath})
     */
    public record Planned(@NonNull Row row, @NonNull String hostPath, @NonNull String copyPath, @NonNull String label,
                          @NonNull VolumeOperations operations) {
    }

    /** @return every kept volume of an owner on its server as {@link #hold} would hold it, under {@code label} */
    public static @NonNull List<Planned> plannedHolds(int ownerInstanceId, @NonNull String serverName,
                                                      @NonNull String label) {
        List<Planned> planned = new ArrayList<>();
        List<Row> kept = new ArrayList<>();
        for (Row volume : keptFor(ownerInstanceId)) {
            String containerPath = volume.get(InstanceVolumeModel.CONTAINER_PATH);
            if (volume.get(InstanceVolumeModel.NAME) != null && containerPath != null && !containerPath.isBlank()) {
                kept.add(volume);
            }
        }
        if (kept.isEmpty()) {
            return planned;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Row volume : kept) {
            Located located = locate(volume, server);
            VolumeOperations onArea = operations.of(located);
            planned.add(new Planned(volume, located.hostPath(), onArea.holdPath(located.hostPath(), label), label,
                onArea));
        }
        return planned;
    }

    /**
     * Removes held copies an operation journaled ({@link Planned#copyPath}); a copy that is not there is passed, and
     * one the host could not remove is logged and answered, never thrown.
     *
     * @return the copies that could not be removed
     */
    public static @NonNull List<String> removeHeld(@NonNull String serverName, @NonNull Collection<String> copyPaths) {
        List<String> left = new ArrayList<>();
        if (copyPaths.isEmpty()) {
            return left;
        }
        AreaOperations operations = new AreaOperations(requireHost(serverName));
        for (String copy : copyPaths) {
            VolumeOperations onArea = operations.ofPath(copy);
            try {
                if (!Boolean.FALSE.equals(onArea.present(copy))) {
                    onArea.deleteSnapshot(copy);
                }
            } catch (RuntimeException unremoved) {
                Blast.log("VOLUMES: could not remove the held copy", copy, "-", unremoved.getMessage());
                left.add(copy);
            }
        }
        return left;
    }

    /**
     * Whether a bind source is one of an instance's own held copies under {@code label}: a kept volume's or a folder
     * it owns, the place recomputed from the label ({@link VolumeOperations#holdPath}), never taken from the caller.
     *
     * AIDEV-NOTE: the one permit for a copy in the snapshot tree, asked by the bind guard
     * (ContainerHardening.requireOwnVolumeSource) for a container labelled with the hold it reads (a Borg helper);
     * such a bind is read only, which the guard requires.
     */
    public static boolean isHeldCopyOf(@NonNull String source, int instanceId, @NonNull String label) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Integer serverId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        if (serverId == null) {
            return false;
        }
        String serverName = HostModel.nameOf(serverId);
        try {
            for (Planned planned : plannedHolds(instanceId, serverName, label)) {
                if (planned.copyPath().equals(source)) {
                    return true;
                }
            }
            for (Planned planned : SharedFolders.plannedHolds(
                    Models.get(SharedFolderModel.class).findOwnedBy(List.of(instanceId)), label)) {
                if (planned.copyPath().equals(source)) {
                    return true;
                }
            }
        } catch (RuntimeException unjudged) {
            return false;
        }
        return false;
    }

    /**
     * Puts the named declared volumes of an owner back as their snapshots hold them ({@link VolumeOperations#revert}),
     * each with its size limit again; a volume not named keeps what it holds.
     *
     * @param snapshots volume name to the snapshot's host path
     * @throws Violations {@code volume_unknown} naming an undeclared volume, checked before any goes, or naming why the
     *                    host could not put one back
     */
    public static void revertAll(int ownerInstanceId, @NonNull String serverName,
                                 @NonNull Map<String, String> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        Map<String, Row> declared = new LinkedHashMap<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            declared.put(volume.get(InstanceVolumeModel.NAME), volume);
        }
        for (String name : snapshots.keySet()) {
            if (!declared.containsKey(name)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", name));
            }
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Map.Entry<String, String> snapshot : snapshots.entrySet()) {
            Located located = locate(declared.get(snapshot.getKey()), server);
            VolumeOperations onArea = operations.of(located);
            onArea.revert(located.hostPath(), snapshot.getValue());
            Long quota = located.volume().get(InstanceVolumeModel.QUOTA_BYTES);
            if (quota != null && quota > 0) {
                onArea.setQuota(located.hostPath(), quota);
            }
        }
    }

    /**
     * Removes snapshots an owner kept on its host (an app snapshot's), each with its empty folder of the snapshot tree.
     *
     * @throws Violations naming the first the host could not remove; the ones before it are gone
     */
    public static void deleteSnapshots(@NonNull String serverName, @NonNull Collection<String> snapshotPaths) {
        if (snapshotPaths.isEmpty()) {
            return;
        }
        AreaOperations operations = new AreaOperations(requireHost(serverName));
        for (String snapshotPath : snapshotPaths) {
            operations.ofPath(snapshotPath).deleteSnapshot(snapshotPath);
        }
    }

    /**
     * The named folders of an owner as they stood before a replace: read-only snapshots kept until the replace is
     * proven (the app runs on what it was given), put back when it fails, removed on close either way.
     *
     * AIDEV-NOTE: the in-place restore's way back (BUILD F36, N1): a restore that replaced the data and then could not
     * start the app put the old data back from here, instead of leaving the app down on half-proven data. It costs no
     * room until files change ({@link VolumeOperations#snapshot}).
     *
     * AIDEV-NOTE: planned first, taken after ({@link #plan}, {@link #takeCopies}): each copy's place is fixed by its
     * label alone ({@link VolumeOperations#holdPath}), so a restore notes it in its journal BEFORE the copy exists and a
     * process killed in between leaves no copy its next boot cannot name (LE8, RS2's gap).
     */
    public static final class RollbackPoint implements AutoCloseable {

        /** The first word of a rollback copy's name after its folder's, then the instant it was planned. */
        public static final String LABEL = "rollback";

        private final int ownerInstanceId;
        private final @NonNull String serverName;
        private final Map<String, String> snapshots = new LinkedHashMap<>();
        private final Map<String, PlannedCopy> planned = new LinkedHashMap<>();

        /** Where one folder's copy goes and the kind that takes it there. */
        private record PlannedCopy(@NonNull VolumeOperations kind, @NonNull String hostPath, @NonNull String label,
                                   @NonNull String copy) {
        }

        private RollbackPoint(int ownerInstanceId, @NonNull String serverName) {
            this.ownerInstanceId = ownerInstanceId;
            this.serverName = serverName;
        }

        /**
         * The point a restore recorded ({@link #snapshots}), to put back or remove after a restart.
         *
         * @param snapshots folder name to the host path of its rollback snapshot
         */
        public static @NonNull RollbackPoint recorded(int ownerInstanceId, @NonNull String serverName,
                                                      @NonNull Map<String, String> snapshots) {
            RollbackPoint point = new RollbackPoint(ownerInstanceId, serverName);
            point.snapshots.putAll(snapshots);
            return point;
        }

        /**
         * Fixes where each named folder that exists as a declared volume of the owner is copied, taking nothing.
         *
         * @throws Violations naming a folder that is no declared volume of the owner
         */
        public static @NonNull RollbackPoint plan(int ownerInstanceId, @NonNull String serverName,
                                                  @NonNull Collection<String> names) {
            RollbackPoint point = new RollbackPoint(ownerInstanceId, serverName);
            if (names.isEmpty()) {
                return point;
            }
            Row server = requireHost(serverName);
            AreaOperations operations = new AreaOperations(server);
            String label = LABEL + "-" + VolumeOperations.stamp(Now.instant());
            for (String name : names) {
                Located located = locate(requireDeclared(ownerInstanceId, name), server);
                VolumeOperations kind = operations.of(located);
                point.planned.put(name, new PlannedCopy(kind, located.hostPath(), label,
                    kind.holdPath(located.hostPath(), label)));
            }
            return point;
        }

        /** @return the host path each planned folder's copy has or will have, by folder name */
        public @NonNull Map<String, String> planned() {
            Map<String, String> paths = new LinkedHashMap<>();
            this.planned.forEach((name, copy) -> paths.put(name, copy.copy()));
            return paths;
        }

        /**
         * Takes every planned copy at its planned place.
         *
         * @throws Violations naming the folder the host could not snapshot; the ones before it are removed
         */
        public void takeCopies() {
            try {
                for (Map.Entry<String, PlannedCopy> entry : this.planned.entrySet()) {
                    PlannedCopy copy = entry.getValue();
                    this.snapshots.put(entry.getKey(), copy.kind().hold(copy.hostPath(), copy.label()));
                }
            } catch (RuntimeException failed) {
                this.close();
                throw failed;
            }
        }

        /** Puts every folder back as it stood when the point was taken. */
        public void putBack() {
            revertAll(this.ownerInstanceId, this.serverName, this.snapshots);
        }

        /** @return the host path of each folder's rollback snapshot, by folder name */
        public @NonNull Map<String, String> snapshots() {
            return Map.copyOf(this.snapshots);
        }

        /** Removes the snapshots; one the host could not remove is logged, never thrown over the outcome. */
        @Override
        public void close() {
            if (this.snapshots.isEmpty()) {
                return;
            }
            AreaOperations operations = new AreaOperations(requireHost(this.serverName));
            for (String snapshot : this.snapshots.values()) {
                try {
                    operations.ofPath(snapshot).deleteSnapshot(snapshot);
                } catch (RuntimeException cleanupFailed) {
                    Blast.log("VOLUMES: could not remove the rollback snapshot", snapshot, "-",
                        cleanupFailed.getMessage());
                }
            }
            this.snapshots.clear();
        }
    }

    /**
     * What the folders of an owner held by copies ({@link #keptFor}) hold on its host now, read without touching them:
     * what the room check of a backup, a copy or a move judges before anything stops. A folder that is not kept, or
     * whose files never change and are sent one by one, takes no room where the archive is built.
     *
     * @return the bytes they hold together, null when the host cannot count one of them
     */
    public static @Nullable Long usedBytesAll(int ownerInstanceId, @NonNull String serverName) {
        List<Row> declared = keptFor(ownerInstanceId);
        if (declared.isEmpty()) {
            return 0L;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        long total = 0;
        for (Row volume : declared) {
            if (volume.get(InstanceVolumeModel.NAME) == null) {
                continue;
            }
            Located located = locate(volume, server);
            long used = operations.of(located).usage(located.hostPath());
            if (used < 0) {
                return null;
            }
            total += used;
        }
        return total;
    }

    /**
     * One declared folder at its size limit, read off its backend's own accounting: what no write, a game's save
     * among them, goes into any more.
     */
    public record Full(@NonNull Row volume, long used, long limit) {
    }

    /** How close to its limit a folder counts as full: less room than one save of a running game writes. */
    private static final long FULL_MARGIN_BYTES = 1024L * 1024;

    /**
     * The first declared folder of an owner that is full ({@link Full}); a folder without a limit never is.
     *
     * @return null when none is, or none could be measured
     */
    public static @Nullable Full fullFolder(int ownerInstanceId, @NonNull String serverName) {
        AreaOperations operations = null;
        Row server = null;
        for (Row volume : declaredFor(ownerInstanceId)) {
            Long limit = volume.get(InstanceVolumeModel.QUOTA_BYTES);
            String name = volume.get(InstanceVolumeModel.NAME);
            if (limit == null || limit <= 0 || name == null) {
                continue;
            }
            if (operations == null) {
                server = requireHost(serverName);
                operations = new AreaOperations(server);
            }
            long used;
            try {
                Located located = locate(volume, server);
                used = operations.of(located).usage(located.hostPath());
            } catch (RuntimeException unmeasured) {
                // A storage that cannot count its folders is never judged full here; its own lane says what it lacks.
                continue;
            }
            if (used >= 0 && used + FULL_MARGIN_BYTES >= limit) {
                return new Full(volume, used, limit);
            }
        }
        return null;
    }

    /**
     * Create every declared volume of an owner on its host and unpack the captured contents into the ones named,
     * giving them to the kind's volume owner.
     *
     * AIDEV-NOTE: the caller has DECLARED them (a restore from the manifest, a migration keeps its rows); this
     * refuses a payload for a volume the owner does not declare rather than unpacking it nowhere.
     *
     * @param contents volume name to the tar {@link #archiveAll} wrote
     * @throws Violations naming the volume the host could not create or write
     */
    public static void restoreAll(int ownerInstanceId, @NonNull String serverName,
                                  @NonNull Map<String, Path> contents, @Nullable Integer ownerUid) {
        fillAll(ownerInstanceId, serverName, contents.keySet(), ownerUid, fromTars(contents, ownerUid));
    }

    /**
     * {@link #restoreAll}, each named volume filled by {@code filler} (which gives its entries to the kind's volume
     * owner itself where it names one).
     *
     * @throws Violations {@code volume_unknown} naming an undeclared volume, before any is filled
     */
    public static void fillAll(int ownerInstanceId, @NonNull String serverName, @NonNull Collection<String> names,
                               @Nullable Integer ownerUid, @NonNull Filler filler) {
        if (names.isEmpty()) {
            return;
        }
        Map<String, String> mounts = mountsFor(ownerInstanceId, serverName, ownerUid);
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        Map<String, Located> located = new LinkedHashMap<>();
        for (String name : names) {
            Row volume = declaredNamed(ownerInstanceId, name);
            Located at = volume == null ? null : locate(volume, server);
            if (at == null || !mounts.containsKey(at.hostPath())) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", name));
            }
            located.put(name, at);
        }
        for (Map.Entry<String, Located> folder : located.entrySet()) {
            filler.fill(folder.getKey(), folder.getValue().hostPath(), operations.of(folder.getValue()));
        }
    }

    /**
     * Gives the named folders, just put back from the archive of an app that ran as its own user, to the user their
     * owner here runs as ({@link VolumeOperations#renumber}).
     *
     * @throws Violations {@code volume_own_failed} naming the first folder its server could not give
     */
    public static void renumberAll(int ownerInstanceId, @NonNull String serverName, @NonNull Collection<String> names,
                                   int uid) {
        if (names.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (String name : names) {
            Located located = locate(requireDeclared(ownerInstanceId, name), server);
            operations.of(located).renumber(located.hostPath(), uid);
        }
    }

    /**
     * Replace the contents of the named declared volumes with captured ones: each directory is destroyed and made
     * again with its quota and the kind's volume owner, then unpacked; a volume not named keeps what it holds.
     *
     * AIDEV-NOTE: the REPLACE of an in-place restore (a snapshot's, a backup's), never a merge: what was written since
     * the capture is gone afterwards, as the named-volume lane's restore removes the volume first. Every name is
     * checked BEFORE the first directory goes, so a payload naming a volume the owner no longer declares changes
     * nothing.
     *
     * @param contents volume name to the tar {@link #archiveAll} wrote
     * @throws Violations {@code volume_unknown} naming an undeclared volume, or naming the backend when the host
     *                    could not remove, create or write one
     */
    public static void replaceAll(int ownerInstanceId, @NonNull String serverName,
                                  @NonNull Map<String, Path> contents, @Nullable Integer ownerUid) {
        if (contents.isEmpty()) {
            return;
        }
        Map<String, String> declared = declaredPaths(ownerInstanceId);
        for (String name : contents.keySet()) {
            if (!declared.containsKey(name)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", name));
            }
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (String name : contents.keySet()) {
            Located located = locate(requireDeclared(ownerInstanceId, name), server);
            operations.of(located).destroy(located.hostPath());
        }
        restoreAll(ownerInstanceId, serverName, contents, ownerUid);
    }

    /** @return each declared volume's name to the container path it mounts at, in declaration order */
    public static @NonNull Map<String, String> declaredPaths(int ownerInstanceId) {
        Map<String, String> paths = new LinkedHashMap<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            String name = volume.get(InstanceVolumeModel.NAME);
            String containerPath = volume.get(InstanceVolumeModel.CONTAINER_PATH);
            if (name != null && containerPath != null && !containerPath.isBlank()) {
                paths.put(name, containerPath);
            }
        }
        return paths;
    }

    /**
     * The declared volumes of an owner whose folders were never filled from its image ({@link
     * InstanceVolumeModel#FILLED_AT}): what its next deploy gives their first use.
     *
     * @return volume name to container path, in declaration order
     */
    public static @NonNull Map<String, String> unfilled(int ownerInstanceId) {
        Map<String, String> unfilled = new LinkedHashMap<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            String name = volume.get(InstanceVolumeModel.NAME);
            String containerPath = volume.get(InstanceVolumeModel.CONTAINER_PATH);
            if (name != null && containerPath != null && !containerPath.isBlank()
                    && volume.get(InstanceVolumeModel.FILLED_AT) == null) {
                unfilled.put(name, containerPath);
            }
        }
        return unfilled;
    }

    /** @return the names among an owner's volumes never filled whose fill from the image began and never completed */
    public static @NonNull Set<String> fillsBegun(int ownerInstanceId) {
        Set<String> begun = new LinkedHashSet<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            if (volume.get(InstanceVolumeModel.FILLED_AT) == null
                    && volume.get(InstanceVolumeModel.FILL_BEGAN_AT) != null) {
                begun.add(volume.get(InstanceVolumeModel.NAME));
            }
        }
        return begun;
    }

    /**
     * Records that the named folders of an owner were filled once: by its image's files, by its owner's files found
     * there at its first use, or by the files a move or a restore carried in. A folder stamped before keeps its first
     * stamp; a fill begun is settled.
     */
    public static void markFilled(int ownerInstanceId, @NonNull Collection<String> names) {
        if (names.isEmpty()) {
            return;
        }
        Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(ownerInstanceId))
            .where(InstanceVolumeModel.NAME.in(List.copyOf(names)))
            .where(InstanceVolumeModel.FILLED_AT.isNull())
            .assign(InstanceVolumeModel.FILLED_AT, Now.instant())
            .assign(InstanceVolumeModel.FILL_BEGAN_AT, null).updateAll();
    }

    /**
     * Records whether a fill from the image of the named folder of an owner is under way: begun before its first
     * byte, or settled again once its leftovers were emptied.
     */
    public static void markFillBegun(int ownerInstanceId, @NonNull String name, boolean begun) {
        Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(ownerInstanceId))
            .where(InstanceVolumeModel.NAME.eq(name))
            .where(InstanceVolumeModel.FILLED_AT.isNull())
            .assign(InstanceVolumeModel.FILL_BEGAN_AT, begun ? Now.instant() : null).updateAll();
    }

    /**
     * @return bytes free on the areas the owner's folders live on, the least of them when they are on several (each
     *         area must hold what lands there, and the payload is not split per area), or on the area a first folder
     *         of it would be placed on: what a restore or a move into its folders is judged against
     */
    public static long availableBytesFor(int ownerInstanceId, @NonNull String serverName) {
        Row server = requireHost(serverName);
        Map<Integer, StorageAreas.Area> areas = new LinkedHashMap<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
            areas.put(area.id(), area);
        }
        if (areas.isEmpty()) {
            StorageAreas.Area placed = placementFor(ownerInstanceId, server);
            areas.put(placed.id(), placed);
        }
        long least = Long.MAX_VALUE;
        for (StorageAreas.Area area : areas.values()) {
            long free = StorageAreas.operations(server, area).availableBytes(area.root());
            if (free < 0) {
                return free;
            }
            least = Math.min(least, free);
        }
        return least;
    }

    /**
     * @return bytes free on the area a new record of this kind would have its first folder placed on: what a restore
     *         into a record not made yet is judged against
     */
    public static long availableBytesForNew(@NonNull InstanceKindHandler kind, @NonNull String serverName) {
        Row server = requireHost(serverName);
        StorageAreas.Area area = StorageAreas.place(server, kind.storageNeed(), List.of()).area();
        return StorageAreas.operations(server, area).availableBytes(area.root());
    }

    /** @return the size and free bytes of the volume storage of {@code serverName}, null when it could not answer */
    public static @Nullable DiskSpace spaceOn(@NonNull String serverName) {
        Row server = requireHost(serverName);
        return StorageAreas.operations(server, StorageAreas.first(server)).space(VolumeBackends.volumeRoot());
    }

    /**
     * Remove an owner's volume directories from ONE host, keeping its declarations: what a move leaves on the host it
     * left, or landed on a host it never reached. Absent directories are fine.
     *
     * @throws Violations naming the backend when the host cannot remove one
     */
    public static void removeFrom(int ownerInstanceId, @NonNull String serverName) {
        List<String> names = new ArrayList<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            String name = volume.get(InstanceVolumeModel.NAME);
            if (name != null) {
                names.add(name);
            }
        }
        removeFrom(ownerInstanceId, serverName, names);
    }

    /**
     * {@link #removeFrom(int, String)} for the named volumes only, their declarations kept.
     *
     * @throws Violations naming the backend when the host cannot remove one
     */
    public static void removeFrom(int ownerInstanceId, @NonNull String serverName,
                                  @NonNull Collection<String> names) {
        if (names.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (String name : names) {
            Row volume = declaredNamed(ownerInstanceId, name);
            if (volume == null) {
                operations.of(StorageAreas.first(server)).destroy(hostPathFor(ownerInstanceId, name));
                continue;
            }
            Located located = locate(volume, server);
            operations.of(located).destroy(located.hostPath());
        }
        pruneOwner(operations, server, ownerInstanceId);
    }

    /**
     * Whether two hosts keep their volumes on the SAME storage (both the controller's own machine, or one ssh
     * target), where a volume's path names one directory for both and a move has nothing to carry.
     *
     * AIDEV-NOTE: load-bearing for the move's cleanup: removing the "source" directories of a move between two host
     * records of one machine would delete the only copy.
     */
    public static boolean sameStorage(@NonNull String firstServer, @NonNull String secondServer) {
        VolumeOperations.Hosts hosts = VolumeOperations.HOSTS.require();
        return hosts.storageOf(requireHost(firstServer)).equals(hosts.storageOf(requireHost(secondServer)));
    }

    /**
     * Records what each volume of one owner currently occupies, by its backend's own accounting; never throws, the
     * number is advisory.
     */
    public static void refreshUsage(int ownerInstanceId, @NonNull String serverName) {
        try {
            Row server = requireHost(serverName);
            AreaOperations operations = new AreaOperations(server);
            for (Row volume : declaredFor(ownerInstanceId)) {
                if (volume.get(InstanceVolumeModel.NAME) == null) {
                    continue;
                }
                Located located = locate(volume, server);
                long used = operations.of(located).usage(located.hostPath());
                if (used < 0) {
                    continue;
                }
                Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.ID.eq(volume.get(InstanceVolumeModel.ID)))
                    .assign(InstanceVolumeModel.USED_BYTES, used)
                    .assign(InstanceVolumeModel.OBSERVED_AT, Now.instant()).updateAll();
            }
        } catch (RuntimeException unreadable) {
            Blast.log("VOLUMES: could not refresh usage of instance", ownerInstanceId,
                "-", unreadable.getMessage());
        }
    }

    /**
     * Records what every declared folder occupies, owner by owner: the folders' reading of the disk sweep
     * ({@code ObserveInstanceDisk}), so a read says a folder's use from a stored fact and never measures a disk itself
     * (R10 Q7: every folder read "not measured yet").
     */
    public static void refreshAllUsage() {
        Set<Integer> owners = new LinkedHashSet<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find().all()) {
            owners.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
        }
        owners.remove(null);
        if (owners.isEmpty()) {
            return;
        }
        for (Row owner : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(owners))).all()) {
            refreshUsage(owner.get(InstanceModel.ID), HostModel.canonicalNameOf(owner.get(InstanceModel.HOST_ID)));
        }
    }

    /**
     * Destroy every declared volume of an instance and forget the declarations.
     *
     * AIDEV-NOTE: the ONE irreversible verb of this tier, and it exists only because a
     * consumer asked for it by name (the workspace's "delete data" destroy).
     * It is never reached by an ordinary destroy: {@code InstanceService.destroy}
     * keeps volumes, because a soft-deleted record's data must survive the record.
     *
     * @return the host paths that were removed
     */
    public static @NonNull List<String> destroyAll(int ownerInstanceId,
                                                   @NonNull String serverName) {

        List<Row> declared = declaredFor(ownerInstanceId);
        List<String> removed = new ArrayList<>();

        if (declared.isEmpty()) {
            return removed;
        }

        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        InstanceVolumeModel model = Models.get(InstanceVolumeModel.class);

        for (Row volume : declared) {
            if (volume.get(InstanceVolumeModel.NAME) == null) {
                continue;
            }
            Located located = locate(volume, server);
            operations.of(located).destroy(located.hostPath());
            removed.add(located.hostPath());
        }
        pruneOwner(operations, server, ownerInstanceId);

        model.find().where(InstanceVolumeModel.INSTANCE_ID.eq(ownerInstanceId)).delete();
        FolderSplits.forget(ownerInstanceId, null);

        return removed;
    }

    /**
     * AIDEV-NOTE: an ordinary destroy deliberately keeps volumes, and that is a decision,
     * not a gap.
     * An application delete is a SOFT delete (deleted_at), so its data must survive it --
     * the same rule the site tier already applied to its volumes, and for the same reason:
     * a volume is unrecoverable, so removing one is a human act with the data still there.
     * A volume of a soft-deleted owner surfaces through the reconciler as an orphan.
     * {@link #destroyOne} is that human act's mechanism (the Volumes tab's typed-confirm
     * delete).
     */

    /**
     * Destroy ONE declared volume: directory removed at the daemon, then the row --
     * daemon first, so a failed removal keeps the declaration as evidence.
     *
     * @return the removed host path
     * @throws Violations naming the backend when the host cannot remove it
     */
    public static @NonNull String destroyOne(int ownerInstanceId, @NonNull String name,
                                             @NonNull String serverName) {
        Row volume = declaredNamed(ownerInstanceId, name);
        if (volume == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", name));
        }
        Row server = requireHost(serverName);
        Located located = locate(volume, server);
        AreaOperations operations = new AreaOperations(server);
        operations.of(located).destroy(located.hostPath());
        pruneOwner(operations, server, ownerInstanceId);
        forget(ownerInstanceId, name);
        return located.hostPath();
    }

    /** Forgets one declaration of an owner, its folder left as it is. */
    public static void forget(int ownerInstanceId, @NonNull String name) {
        Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(ownerInstanceId))
            .where(InstanceVolumeModel.NAME.eq(name))
            .delete();
        FolderSplits.forget(ownerInstanceId, name);
    }

    /**
     * The paths inside at which the release serving an app had its folders bound, asked by the create of another
     * container of that app (the release replacing it): where a folder no longer bound left its mount point.
     *
     * @param instanceId the workload being made, null for none
     * @return none for a workload that is no release of an app, or that is the one serving
     */
    public static @NonNull List<String> formerMountTargets(@Nullable Integer instanceId) {
        Row instance = instanceId == null ? null : Models.get(InstanceModel.class).findById(instanceId);
        int owner = instance == null ? 0 : ApplicationReleases.linkOwnerOf(instance);
        Row serving = instance == null || owner == instanceId ? null : ApplicationReleases.ownedServing(owner);
        if (serving == null || instanceId.equals(serving.get(InstanceModel.ID))) {
            return List.of();
        }
        return List.copyOf(EnvVars.toMap(InstanceModel.settingsOf(serving).get(ApplicationReleases.VOLUME_MOUNTS))
            .values());
    }

    // -- internals -------------------------------------------------------------

    /**
     * Remove an owner's folder once its last volume left it empty (Delete with data used to leave
     * {@code <volumes>/<id>} behind on the host).
     *
     * AIDEV-NOTE: logged, never thrown: it follows a removal that already happened, and a host whose installed helper
     * predates the prune verb refuses it until the installer runs again; the empty folder is litter, not data.
     */
    private static void pruneOwner(@NonNull AreaOperations operations, @NonNull Row server, int ownerInstanceId) {
        List<StorageAreas.Area> areas = new ArrayList<>(StorageAreas.of(server));
        for (Row volume : declaredFor(ownerInstanceId)) {
            StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
            if (area.drive() != null) {
                areas.add(area);
            }
        }
        for (StorageAreas.Area area : areas) {
            try {
                operations.of(area).pruneOwner(area.root() + "/" + ownerInstanceId);
            } catch (RuntimeException unpruned) {
                Blast.log("VOLUMES: could not remove the empty folder of instance", ownerInstanceId, "on",
                    area.root(), "-", unpruned.getMessage());
            }
        }
    }

    /**
     * Derive one declaration into a mount map.
     *
     * @return its host path, or null when the row names no mount at all
     */
    private static @Nullable Located mountOf(@NonNull Map<String, String> mounts, @NonNull Row volume,
                                             @Nullable Row server) {
        String name = volume.get(InstanceVolumeModel.NAME);
        String containerPath = volume.get(InstanceVolumeModel.CONTAINER_PATH);
        if (name == null || containerPath == null || containerPath.isBlank()) {
            return null;
        }
        if (server == null) {
            // An owner that is gone mounts nothing anywhere; its declared path is said as its row derives it.
            addMount(mounts, hostPathFor(volume.get(InstanceVolumeModel.INSTANCE_ID), name), containerPath);
            return null;
        }
        Located located = locate(volume, server);
        addMount(mounts, located.hostPath(), containerPath);
        return located;
    }


    /**
     * Create one volume's host directory, mark it overwritten in place when it should be before any file is in it,
     * apply its quota and hand it to the workload's uid when one is named.
     *
     * AIDEV-NOTE: the in-place mark is asked of the host at EVERY materialise, not only when the folder is made: a crash
     * between making the folder and marking it left a copy-on-write folder behind. The host's verb reads the mark first
     * (a marked folder is left as it is), marks an empty one, and refuses one that already holds files, which btrfs
     * would leave copy-on-write: that refusal names the volume and what to do. A folder made here whose mark the host
     * refused goes again, so the next attempt makes it anew instead of finding a copy-on-write folder and keeping it.
     *
     * @param declared the owner its declaration gives the folder itself to, applied to a folder made just now; null
     *                 for none
     * @return whether the directory was made just now
     * @throws Violations {@code volume_in_place_lost} for a folder found holding files without its mark
     */
    private static boolean materialize(@NonNull VolumeOperations operations, @NonNull String hostPath,
                                       @Nullable Long quotaBytes, boolean limitNew, @Nullable Integer ownerUid,
                                       @Nullable Owner declared, boolean inPlace, @NonNull String name,
                                       @NonNull Row server) {
        boolean made = operations.create(hostPath);
        if (inPlace) {
            try {
                operations.overwriteInPlace(hostPath);
            } catch (RuntimeException refused) {
                if (!made) {
                    Violations lost = Violations.ofField(InstanceVolumeModel.IN_PLACE.getName(), true,
                        HohenheimMicrocopy.VIOLATIONS.of("volume_in_place_lost").withArg("name", name)
                            .withArg("host", String.valueOf((Object) server.get(HostModel.NAME)))
                            .withArg("reason", HohenheimViolations.reasonOf(refused)));
                    lost.initCause(refused);
                    throw lost;
                }
                try {
                    operations.destroy(hostPath);
                } catch (RuntimeException kept) {
                    refused.addSuppressed(kept);
                }
                throw refused;
            }
        }
        // A limit is written to a folder just made or one whose limit is new, never again on every deploy: giving one
        // first verifies its filesystem's count (VolumeOperations.setQuota).
        if (quotaBytes != null && quotaBytes > 0 && (made || limitNew)) {
            operations.setQuota(hostPath, quotaBytes);
        }
        if (ownerUid != null) {
            operations.own(hostPath, ownerUid);
        }
        if (declared != null && made) {
            try {
                declared.give(operations, hostPath);
            } catch (RuntimeException refused) {
                // A folder made just now holds nothing: it goes, so no declaration is left without the owner it asked.
                try {
                    operations.destroy(hostPath);
                } catch (RuntimeException kept) {
                    refused.addSuppressed(kept);
                }
                throw refused;
            }
        }
        return made;
    }

    /**
     * Makes a declared volume's folder on an area as every materialise makes it (its size limit, its in-place mark or
     * its kind's preference where the area can, its kind's volume owner): the target of a move between areas.
     *
     * @return whether the folder was made just now: false, it was there already
     */
    static boolean makeOn(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull Row volume,
                          @NonNull String hostPath) {
        int ownerId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        Row owner = Models.get(InstanceModel.class).findById(ownerId);
        InstanceKindHandler handler = owner == null ? null : InstanceKinds.handlerOf(owner);
        boolean marked = Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE));
        if (marked) {
            requireInPlaceOn(server, area, volume.get(InstanceVolumeModel.NAME));
        }
        boolean prefers = handler != null && handler.volumesOverwrittenInPlace();
        Integer ownerUid = handler == null ? null
            : handler.volumeOwnerUid(ownerId, String.valueOf((Object) server.get(HostModel.NAME)));
        return materialize(StorageAreas.operations(server, area), hostPath, volume.get(InstanceVolumeModel.QUOTA_BYTES),
            true, ownerUid, Owner.of(volume), overwrittenInPlace(marked, prefers, area.kind()),
            volume.get(InstanceVolumeModel.NAME),
            server);
    }

    /**
     * Gives each named folder of the owner that declares an owner back to it: a first use laid the image's own
     * directory there, its owner and mode included, as Docker fills a new named volume.
     *
     * @param names the volumes whose folders were filled just now
     */
    static void ownDeclaredAfterFill(int ownerInstanceId, @NonNull String serverName,
                                     @NonNull Collection<String> names) {
        if (names.isEmpty()) {
            return;
        }
        Row server = requireHost(serverName);
        AreaOperations operations = new AreaOperations(server);
        for (Row volume : declaredFor(ownerInstanceId)) {
            Owner owner = Owner.of(volume);
            if (owner != null && names.contains(volume.get(InstanceVolumeModel.NAME))) {
                Located located = locate(volume, server);
                owner.give(operations.of(located), located.hostPath());
            }
        }
    }

    /** Records that a declared volume's folder lives on another area now, at that path: a move's switch. */
    static void switchArea(@NonNull Row volume, StorageAreas.@NonNull Area to, @NonNull String hostPath) {
        Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.ID.eq(volume.get(InstanceVolumeModel.ID)))
            .assign(InstanceVolumeModel.AREA_ID, to.id())
            .assign(InstanceVolumeModel.POOL_MEMBER_ID, to.drive() == null ? null : to.drive().memberId())
            .assign(InstanceVolumeModel.HOST_PATH, hostPath).bypassBehaviours().updateAll();
    }

    /** Removes an owner's emptied folder of every area of a server, logged where one could not go. */
    static void pruneOwnerOn(@NonNull Row server, int ownerInstanceId) {
        pruneOwner(new AreaOperations(server), server, ownerInstanceId);
    }

    /**
     * @return the server the owner is on now (an owner naming none is on the controller's own), null for an owner
     *         that is gone
     */
    private static @Nullable Row serverOfOwner(int ownerInstanceId) {
        Row owner = Models.get(InstanceModel.class).findById(ownerInstanceId);
        return owner == null ? null
            : Models.get(HostModel.class).findById(HostModel.canonicalHostId(owner.get(InstanceModel.HOST_ID)));
    }

    /**
     * Where a new folder of the owner goes on its server: beside its other folders, else where its kind's need is
     * offered ({@link StorageAreas#place}).
     */
    private static StorageAreas.@NonNull Area placementFor(int ownerInstanceId, @NonNull Row server) {
        List<StorageAreas.Area> siblings = new ArrayList<>();
        for (Row volume : declaredFor(ownerInstanceId)) {
            siblings.add(StorageAreas.ofVolume(volume, server));
        }
        return StorageAreas.place(server, needOf(ownerInstanceId), siblings).area();
    }

    /**
     * @return the area the owner's folders live on, or its first folder would be placed on; null for an owner on no
     *         server
     */
    public static StorageAreas.@Nullable Area placementOf(int ownerInstanceId) {
        Row server = serverOfOwner(ownerInstanceId);
        return server == null ? null : placementFor(ownerInstanceId, server);
    }

    /**
     * A folder declared as it lands from another app's folder (a restore as a new app, a copy).
     *
     * @param row  the stored declaration
     * @param said where it went instead of its source's area, by name; null when it went there or no source is known
     */
    public record Landed(@NonNull Row row, @Nullable Microcopy said) {
    }

    /**
     * Declares a folder that lands from another app's folder of that name: on the area its source lives on when that
     * area is the owner's server's and holds what a kept folder needs, else where a new folder of the owner goes
     * ({@link #placementFor}), said by name.
     *
     * AIDEV-NOTE: until 2026-12-17 (LE9) a landed folder was always placed anew, so a heavy writer's folder on a slow
     * disposable area came back on the fast standard one beside its siblings.
     *
     * @param source the folder it lands from, null when none is known here: it is placed anew and nothing is said
     */
    public static @NonNull Landed declareLanded(int instanceId, @NonNull String name, @NonNull String containerPath,
                                                @Nullable Long quotaBytes, boolean exclusive,
                                                @Nullable Boolean inPlace, boolean kept, @Nullable Row source) {
        return declareLanded(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, kept, source, null, false);
    }

    /**
     * {@link #declareLanded(int, String, String, Long, boolean, Boolean, boolean, Row)} of a folder whose source lay
     * on another server, or whose source's row is gone: it lands on the owner's server's area of the name its
     * source's area is carried under ({@link StorageAreas#carriedName}), as the same rule judges it.
     *
     * @param carried the carried name of the area its source lay on, as a backup's manifest says it; read only where
     *                no source is known here; null where the manifest does not say (an older backup): it is placed
     *                anew and nothing is said
     */
    public static @NonNull Landed declareLanded(int instanceId, @NonNull String name, @NonNull String containerPath,
                                                @Nullable Long quotaBytes, boolean exclusive,
                                                @Nullable Boolean inPlace, boolean kept, @Nullable Row source,
                                                @Nullable String carried, boolean writeOnce) {
        Row server = serverOfOwner(instanceId);
        Row sourceServer = source == null ? null : serverOfOwner(source.get(InstanceVolumeModel.INSTANCE_ID));
        StorageAreas.Area had = sourceServer == null ? null : StorageAreas.ofVolume(Objects.requireNonNull(source),
            sourceServer);
        String wanted = had != null ? StorageAreas.carriedName(had) : carried;
        StorageAreas.Area area = null;
        Microcopy said = null;
        if (server != null && wanted != null) {
            StorageAreas.Area here = had == null ? null : StorageAreas.byId(server, had.id());
            if (here == null) {
                // The first area stands for the first, as StorageAreas.ofVolume reads it.
                here = had != null && had.first() ? StorageAreas.first(server)
                    : StorageAreas.carriedNamed(server, wanted);
            }
            if (here != null && (!kept || writeOnce || needOf(instanceId).satisfiedBy(here.kind()))) {
                area = here;
            } else {
                area = placementFor(instanceId, server);
                said = HohenheimMicrocopy.STORAGE_AREA.of(here == null ? "landed_area_elsewhere"
                    : "landed_area_lacks_need").withArg("name", name).withArg("had", had != null ? had.words()
                        : HohenheimMicrocopy.STORAGE_AREA.of("area_carried").withArg("name", wanted))
                    .withArg("area", area.words()).withArg("need", needOf(instanceId).words());
            }
        }
        return new Landed(declare(instanceId, name, containerPath, quotaBytes, exclusive, inPlace, null, area, false,
            null, kept, writeOnce), said);
    }

    /** @return the carried name of the area a declared folder lies on, on its owner's server; null for none */
    public static @Nullable String carriedAreaOf(@NonNull Row volume) {
        Row server = serverOfOwner(volume.get(InstanceVolumeModel.INSTANCE_ID));
        return server == null ? null : StorageAreas.carriedName(StorageAreas.ofVolume(volume, server));
    }

    /** @return {@link #carriedAreaOf(Row)} of the owner's folder of that name, null for none */
    public static @Nullable String carriedAreaOf(int ownerInstanceId, @NonNull String name) {
        Row volume = declaredNamed(ownerInstanceId, name);
        return volume == null ? null : carriedAreaOf(volume);
    }

    /**
     * Says where each folder of the owner lands when it moves to another server, before it moves: on that server's area
     * of its area's carried name, else on its first area, as {@link StorageAreas#ofVolume} reads it there.
     *
     * @return per folder, in declaration order, the area it lands on by name; empty for an owner on no server
     */
    public static @NonNull List<Microcopy> landingWords(int ownerInstanceId, int targetServerId) {
        Row source = serverOfOwner(ownerInstanceId);
        Row target = Models.get(HostModel.class).findById(targetServerId);
        List<Microcopy> words = new ArrayList<>();
        if (source == null || target == null) {
            return words;
        }
        for (Row volume : declaredFor(ownerInstanceId)) {
            StorageAreas.Area had = StorageAreas.ofVolume(volume, source);
            StorageAreas.Area lands = StorageAreas.ofVolume(volume, target);
            boolean named = had.first() || !lands.first()
                || StorageAreas.carriedName(had).equalsIgnoreCase(StorageAreas.carriedName(lands));
            words.add(HohenheimMicrocopy.STORAGE_AREA.of(named ? "move_folder_lands" : "move_folder_lands_first")
                .withArg("name", volume.get(InstanceVolumeModel.NAME)).withArg("area", lands.words())
                .withArg("server", HostModel.nameOf(targetServerId))
                .withArg("had", StorageAreas.carriedName(had)));
        }
        return words;
    }

    /**
     * Pins each folder of the owner to the area it reads as on the server a move handed it to ({@link
     * StorageAreas#ofVolume}), so a later rename of an area never moves where its files are read.
     *
     * AIDEV-NOTE: called once the move's handoff is written, never before: until then the source's own removal and a
     * roll back read each row on the source, where only its own area id names the right folder.
     */
    public static void pinAreas(int ownerInstanceId, int serverId) {
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            return;
        }
        for (Row volume : declaredFor(ownerInstanceId)) {
            Integer areaId = volume.get(InstanceVolumeModel.AREA_ID);
            StorageAreas.Area area = StorageAreas.ofVolume(volume, server);
            if (areaId != null && areaId != area.id()) {
                switchArea(volume, area, pathOn(area, ownerInstanceId, volume.get(InstanceVolumeModel.NAME)));
            }
        }
    }

    /** @return what the owner's kind asks of the area its folders live on */
    public static @NonNull StorageNeed needOf(int ownerInstanceId) {
        Row owner = Models.get(InstanceModel.class).findById(ownerInstanceId);
        InstanceKindHandler handler = owner == null ? null : InstanceKinds.handlerOf(owner);
        return handler == null ? StorageNeed.SNAPSHOTS : handler.storageNeed();
    }

    /** @throws Violations {@code volume_unknown} for a name the owner does not declare */
    private static @NonNull Row requireDeclared(int ownerInstanceId, @NonNull String name) {
        Row volume = declaredNamed(ownerInstanceId, name);
        if (volume == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", name));
        }
        return volume;
    }

    private static @NonNull Row requireHost(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_host_unknown")
                .withArg("name", serverName));
        }
        return server;
    }

    /**
     * A volume name is a single path segment, and nothing else.
     *
     * AIDEV-NOTE: public because the create-from-template copy
     * ({@code InstanceTemplates}) asks this BEFORE the instance row exists, and a second
     * spelling of "what a volume name may be" is exactly the drift this class refuses.
     *
     * @throws Violations {@code volume_name_invalid}
     */
    public static void requirePlainName(@NonNull String name) {
        if (name.isBlank() || name.contains("/") || name.contains("\\")
                || name.equals(".") || name.equals("..") || name.startsWith("-")) {
            throw Violations.ofField(InstanceVolumeModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("volume_name_invalid")
                    .withArg("name", name));
        }
    }

    /** @return a size limit in bytes, null for none */
    private static @Nullable Long limitOf(@Nullable Long quotaBytes) {
        return quotaBytes == null || quotaBytes <= 0 ? null : quotaBytes;
    }
}
