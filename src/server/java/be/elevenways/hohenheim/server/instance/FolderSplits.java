package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.FolderSplitModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.files.FileSource;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * A folder inside an app's volume becomes a volume of its own: on the same storage, its files' data shared and never
 * copied, or on another storage area of its server, copied there. It is filled from a held copy while the app runs, and
 * what is new is taken over in the short stop of a new release that mounts both. The volume is mounted OVER the folder,
 * which stays where it is as the way back until a person says the volume is good ({@link #keep}) or takes it back
 * ({@link #undo}).
 *
 * AIDEV-NOTE: which of the two holds the app's files is said by the mounts of the release that serves, never by what is
 * declared: every swap between a release with the volume and one without (a deploy, a roll back, a refused candidate, a
 * restart of Hohenheim in its middle) hands the files over while both stand stopped ({@link #carry}, asked by
 * ReleaseEngine). Into the volume the folder's files are taken as they are and compared; back into the folder only what
 * it lacks, never over a file there, so a damaged volume cannot reach the way back.
 *
 * AIDEV-NOTE: for release-built apps, whose kept folders always lie on storage with instant snapshots
 * ({@link InstanceVolumes#requireKeepable}). A storage that does not share data between two folders (ZFS) is refused,
 * naming the room a copy would take, unless another area is named: its room is judged first, and keeping the split
 * reads every byte of both sides there. The copying itself is the helper's volume-split arm.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FolderSplits {

    /** The label of the held copy the volume is first filled from. */
    private static final String HOLD = "split-";
    private static final int NAMED = 5;

    private FolderSplits() {
    }

    // -- what is open -------------------------------------------------------------------------------------------------

    /** @return the app's splits nobody ended yet */
    static @NonNull List<Row> openOf(int instanceId) {
        return Models.get(FolderSplitModel.class).find().where(FolderSplitModel.INSTANCE_ID.eq(instanceId)).all();
    }

    /** @return whether a folder of the app is being split off or its split waits for a person's word */
    public static boolean anyOpen(int instanceId) {
        return !openOf(instanceId).isEmpty();
    }

    /**
     * @param now the instant a split nothing serves is judged by: one just begun is still being filled
     * @return every app's splits that wait for a person: the app reads the new volume and nobody kept or undid it, or
     *         it reads the folder still though an hour passed since the split was last worked on
     */
    public static @NonNull List<Row> waiting(@NonNull Instant now) {
        return Models.get(FolderSplitModel.class).find().all().stream().filter(split ->
            split.get(FolderSplitModel.SERVES_SINCE) != null
                || !lastWorkedOn(split).isAfter(now.minus(Duration.ofHours(1)))).toList();
    }

    /** @return when the split's record was last written */
    public static @NonNull Instant lastWorkedOn(@NonNull Row split) {
        Instant updated = split.get(FolderSplitModel.UPDATED_AT);
        return updated != null ? updated : Objects.requireNonNull((Instant) split.get(FolderSplitModel.CREATED_AT));
    }

    /** @return the open split that made this volume, null for none */
    public static @Nullable Row openFor(@NonNull Row volume) {
        String name = volume.get(InstanceVolumeModel.NAME);
        for (Row split : openOf(volume.get(InstanceVolumeModel.INSTANCE_ID))) {
            if (Objects.equals(name, split.get(FolderSplitModel.NAME))) return split;
        }
        return null;
    }

    /** Refuses an act that would break an open split this volume is a side of. */
    static void requireNone(@NonNull Row volume) {
        String name = volume.get(InstanceVolumeModel.NAME);
        for (Row split : openOf(volume.get(InstanceVolumeModel.INSTANCE_ID))) {
            if (Objects.equals(name, split.get(FolderSplitModel.NAME))
                    || Objects.equals(name, split.get(FolderSplitModel.FROM_NAME))) {
                throw said(split, "volume_split_open");
            }
        }
    }

    /** Forgets the splits a volume is a side of, every one of the app when no name is given: its folders are gone. */
    static void forget(int instanceId, @Nullable String name) {
        for (Row split : openOf(instanceId)) {
            if (name == null || name.equals(split.get(FolderSplitModel.NAME))
                    || name.equals(split.get(FolderSplitModel.FROM_NAME))) {
                Models.get(FolderSplitModel.class).find()
                    .where(FolderSplitModel.ID.eq(split.get(FolderSplitModel.ID))).delete();
            }
        }
    }

    // -- a person's acts ----------------------------------------------------------------------------------------------

    /**
     * Splits a folder off and serves the app from the new volume; asked again for the same folder after a release that
     * was refused, it goes on where that stopped.
     *
     * @param volume the volume the folder lies in
     * @param folder its path inside that volume, or its whole path in the app
     * @param name   the new volume's name
     * @param area   the storage area it goes to, by its name or mount point; null for the one the folder lies on
     * @throws Violations naming why before anything is made, or why the new release was refused, the app then serving
     *                    as before
     */
    public static @NonNull Microcopy split(@NonNull Row volume, @NonNull String folder, @NonNull String name,
                                           @Nullable String area, @NonNull DeployTrigger trigger) {
        return split(volume, folder, name, area, null, null, null, trigger);
    }

    /**
     * {@link #split(Row, String, String, String, DeployTrigger)} naming the folders inside the new volume that are left
     * out of its backups and those whose files do change, and whether its app deletes files of its own there
     * ({@link InsideFolders}).
     */
    public static @NonNull Microcopy split(@NonNull Row volume, @NonNull String folder, @NonNull String name,
                                           @Nullable String area, @Nullable List<String> leftOut,
                                           @Nullable List<String> changing, @Nullable Boolean appDeletes,
                                           @NonNull DeployTrigger trigger) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        String below = below(volume, folder);
        InsideFolders inside = InsideFolders.asked(name, mountOf(volume) + "/" + below, true, leftOut, changing,
            appDeletes, InsideFolders.NONE);
        return held(instanceId, () -> {
            Sides sides = begin(volume, below, name, area);
            fill(sides);
            Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
            if (InstanceVolumes.declaredNamed(instanceId, name) == null) {
                InstanceVolumes.declareOnHost(instanceId, name, sides.mountedAt(), null, false,
                    Boolean.TRUE.equals(volume.get(InstanceVolumeModel.IN_PLACE)), null, null,
                    sides.to.root(), true, false, true);
            }
            if (!inside.equals(InsideFolders.NONE)) {
                inside.mark(Objects.requireNonNull(InstanceVolumes.declaredNamed(instanceId, name)));
            }
            event(instanceId, HohenheimActivityAction.VOLUME_DECLARED, name);
            ReleaseEngine.remount(instanceId, trigger, null);
            Row split = Objects.requireNonNull(Models.get(FolderSplitModel.class).findById(
                sides.split.get(FolderSplitModel.ID)));
            return words(split, "volume_split_done").withArg("app", InstanceModel.nameOf(app))
                .withArg("files", (Integer) split.get(FolderSplitModel.FILES))
                .withArg("bytes", (Long) split.get(FolderSplitModel.BYTES));
        });
    }

    /**
     * The volume is good: every file of the old folder is found in it by path, size and time, then the old folder is
     * emptied and a kept release that reads it dropped.
     *
     * @param dropMissing whether files the volume no longer has, which the app removed since, go with the old folder
     * @throws Violations while no release serves from the volume, or naming files it does not have
     */
    public static @NonNull Microcopy keep(@NonNull Row volume, boolean dropMissing) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        return held(instanceId, () -> {
            Sides sides = Sides.of(requireOpen(volume));
            if (!mounted(sides, servingSettings(instanceId))) {
                throw said(sides.split, "volume_split_not_serving");
            }
            Map<String, FileSource.Found> old = sides.folder();
            Map<String, FileSource.Found> now = sides.volume();
            // What differs in a folder whose files do change, or that no backup holds, is no file the volume lacks.
            InsideFolders inside = InsideFolders.of(volume);
            List<String> all = lacking(old, now);
            List<String> lacking = all.stream().filter(path -> !inside.mayDiffer(path)).toList();
            if (!lacking.isEmpty() && !dropMissing) {
                throw Violations.ofField("drop_missing", false, named(words(sides.split,
                    "volume_split_files_missing"), lacking));
            }
            ReleaseEngine.dropKeptWhere(instanceId, release -> !mounted(sides, release));
            if (sides.elsewhere()) {
                // There every byte of both sides is compared before the first file goes, those that do change too: the
                // old folder is given them as they are now.
                sides.takeOver(volume, all.stream().filter(path -> inside.mayDiffer(path) && now.containsKey(path))
                    .collect(Collectors.toSet()));
            }
            sides.run(VolumeOperations.SplitStep.CLEAR, null);
            Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.ID.eq(volume.get(InstanceVolumeModel.ID)))
                .assign(InstanceVolumeModel.SPLIT_KEPT_AT, Now.instant()).updateAll();
            forget(instanceId, volume.get(InstanceVolumeModel.NAME));
            event(instanceId, HohenheimActivityAction.VOLUME_REDECLARED, volume.get(InstanceVolumeModel.NAME));
            Microcopy kept = words(sides.split, "volume_split_kept").withArg("files", old.size());
            CopiesRoom.count(instanceId);
            SplitCopies left = SplitCopies.of(Objects.requireNonNull(Models.get(InstanceVolumeModel.class).findById(
                volume.get(InstanceVolumeModel.ID))));
            return left == null ? kept : Microcopy.sentences(List.of(kept, left.words()));
        });
    }

    /**
     * Takes a split back: a new release without the volume, what only the volume holds given back to the folder first,
     * then the volume goes.
     *
     * @param dropChanged whether files changed in the volume since the split go with it, the folder's own staying
     * @throws Violations naming such files before anything stops, or files only the volume holds while no release
     *                    serves from it, or why the release was refused, the app then still serving from the volume
     */
    public static @NonNull Microcopy undo(@NonNull Row volume, boolean dropChanged, @NonNull DeployTrigger trigger) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        return held(instanceId, () -> {
            Sides sides = Sides.of(requireOpen(volume));
            InsideFolders inside = InsideFolders.of(volume);
            List<String> changed = dropChanged ? List.of() : changedSince(sides.volume(), sides.folder()).stream()
                .filter(path -> !inside.leavesOut(path)).toList();
            if (!changed.isEmpty()) {
                throw Violations.ofField("drop_changed", false, named(words(sides.split, "volume_split_changed"),
                    changed));
            }
            if (mounted(sides, servingSettings(instanceId))) {
                ReleaseEngine.remount(instanceId, trigger, sides.target);
            }
            if (Boolean.TRUE.equals(sides.split.get(FolderSplitModel.USED))) {
                List<String> lacking = absent(sides.volume(), sides.folder());
                if (!lacking.isEmpty()) {
                    throw Violations.ofForm(named(words(sides.split, "volume_split_only_there"), lacking));
                }
            }
            ReleaseEngine.dropKeptWhere(instanceId, release -> mounted(sides, release));
            InstanceVolumes.destroyOne(instanceId, volume.get(InstanceVolumeModel.NAME),
                String.valueOf((Object) sides.server.get(HostModel.NAME)));
            event(instanceId, HohenheimActivityAction.VOLUME_REDECLARED, sides.split.get(FolderSplitModel.FROM_NAME));
            return words(sides.split, "volume_split_undone");
        });
    }

    /** One act on an app's split under its operation claim, a stop of Hohenheim waiting for its end. */
    static <T> T held(int instanceId, @NonNull Supplier<T> work) {
        try (InstanceMaintenanceWindow.Open open = InstanceMaintenanceWindow.opened()) {
            return ContainerVolumeMoves.exclusiveInOwnScope(new InstanceService(), instanceId, work);
        }
    }

    private static @NonNull Row requireOpen(@NonNull Row volume) {
        Row split = openFor(volume);
        if (split == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_split_none")
                .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
        }
        return split;
    }

    // -- making it ----------------------------------------------------------------------------------------------------

    /** @return the folder's path inside the volume, from that or from its whole path in the app */
    private static @NonNull String below(@NonNull Row volume, @NonNull String folder) {
        String below = below(mountOf(volume), folder);
        if (below == null) {
            throw Violations.ofField("folder", folder, HohenheimMicrocopy.VIOLATIONS.of("volume_split_folder")
                .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
        }
        return below;
    }

    private static @NonNull String mountOf(@NonNull Row volume) {
        return String.valueOf((Object) volume.get(InstanceVolumeModel.CONTAINER_PATH)).replaceAll("/+$", "");
    }

    /**
     * @param at     where a volume is mounted
     * @param folder a folder inside it, by its path there or its whole path in the app
     * @return its path inside the volume, null when it is no plain path of a folder inside one
     */
    static @Nullable String below(@NonNull String at, @NonNull String folder) {
        String mount = at.replaceAll("/+$", "");
        String asked = folder.strip().replaceAll("/+$", "");
        String below = asked.startsWith(mount + "/") ? asked.substring(mount.length() + 1) : asked;
        String[] parts = below.split("/", -1);
        boolean plain = parts.length <= 16 && below.length() <= 1000 && below.chars().noneMatch(c -> c < ' ');
        for (String part : parts) {
            plain &= !part.isEmpty() && !part.equals(".") && !part.equals("..") && !part.startsWith("-");
        }
        return plain ? below : null;
    }

    /** Establishes everything that can refuse the split, then writes its row and makes the empty volume. */
    private static @NonNull Sides begin(@NonNull Row volume, @NonNull String below, @NonNull String name,
                                        @Nullable String areaAsked) {
        int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
        String from = volume.get(InstanceVolumeModel.NAME);
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
        InstanceOperationGuard.requireOperable(app);
        if (!InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_split_releases_only")
                .withArg("app", InstanceModel.nameOf(app)));
        }
        InstanceVolumes.requirePlainName(name);
        Row server = WriteOnceFolders.serverOf(volume);
        StorageAreas.Area lies = InstanceVolumes.locate(volume, server).area();
        StorageAreas.Area asked = areaAsked == null || areaAsked.isBlank() ? lies
            : StorageAreas.named(server, areaAsked);
        String elsewhere = asked.root().equals(lies.root()) ? null : asked.root();
        Row split = null;
        for (Row open : openOf(instanceId)) {
            boolean same = name.equals(open.get(FolderSplitModel.NAME)) && from.equals(open.get(
                FolderSplitModel.FROM_NAME)) && below.equals(open.get(FolderSplitModel.BELOW))
                && (areaAsked == null || areaAsked.isBlank()
                    || Objects.equals(elsewhere, open.get(FolderSplitModel.AREA_ROOT)));
            if (!same || open.get(FolderSplitModel.SERVES_SINCE) != null) throw said(open, "volume_split_open");
            split = open;
        }
        if (split == null && InstanceVolumes.declaredNamed(instanceId, name) != null) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("volume_split_name_taken")
                .withArg("name", name));
        }
        String mount = String.valueOf((Object) volume.get(InstanceVolumeModel.CONTAINER_PATH)).replaceAll("/+$", "")
            + "/" + below;
        for (Row other : InstanceVolumes.declaredFor(instanceId)) {
            String at = String.valueOf((Object) other.get(InstanceVolumeModel.CONTAINER_PATH)) + "/";
            if (!name.equals(other.get(InstanceVolumeModel.NAME)) && at.startsWith(mount + "/")) {
                throw Violations.ofField("folder", below, HohenheimMicrocopy.VIOLATIONS.of("volume_split_mounted")
                    .withArg("path", mount).withArg("name", String.valueOf((Object) other.get(
                        InstanceVolumeModel.NAME))));
            }
        }
        servingSettings(instanceId);
        FolderSplitModel model = Models.get(FolderSplitModel.class);
        boolean fresh = split == null;
        if (fresh) {
            split = model.createEmptyRow();
            split.set(FolderSplitModel.INSTANCE_ID, instanceId);
            split.set(FolderSplitModel.NAME, name);
            split.set(FolderSplitModel.FROM_NAME, from);
            split.set(FolderSplitModel.BELOW, below);
            split.set(FolderSplitModel.AREA_ROOT, elsewhere);
        }
        Sides sides = Sides.of(split);
        long bytes = bytesOf(sides.folder());   // a link or device in it is refused here, naming it
        if (fresh) {
            if (sides.elsewhere()) FolderAreaMoves.requireRoom(name, sides.to, sides.toOperations, bytes);
            if (!Boolean.FALSE.equals(sides.toOperations.present(sides.target))) {
                throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("volume_split_found")
                    .withArg("path", sides.target));
            }
            model.save(split);
        }
        try {
            Row made = Models.get(InstanceVolumeModel.class).createEmptyRow();
            made.set(InstanceVolumeModel.INSTANCE_ID, instanceId);
            made.set(InstanceVolumeModel.NAME, name);
            made.set(InstanceVolumeModel.IN_PLACE, volume.get(InstanceVolumeModel.IN_PLACE));
            InstanceVolumes.makeOn(sides.server, sides.to, made, sides.target);
            if (fresh && !sides.elsewhere() && !(sides.area.kind().supportsSnapshot()
                    && sides.operations.sharesInto(sides.source, below, sides.target))) {
                throw Violations.ofForm(words(split, "volume_split_unshared").withArg("area", sides.area.words())
                    .withArg("needed", bytes).withArg("free", Math.max(0,
                        sides.operations.availableBytes(sides.area.root()))));
            }
        } catch (RuntimeException refused) {
            if (fresh) {
                try {
                    sides.toOperations.destroy(sides.target);
                    forget(instanceId, name);
                } catch (RuntimeException kept) {
                    // The row stays and names the folder: asking again goes on from it.
                    refused.addSuppressed(kept);
                }
            }
            throw refused;
        }
        return sides;
    }

    /**
     * Gives the volume every file the folder holds now, from a held copy, the app running on. A copy that fails, on a
     * full area say, leaves nothing of a volume no release was ever started on; one a restart of Hohenheim cut off is
     * gone on from by asking for the split again.
     */
    private static void fill(@NonNull Sides sides) {
        int instanceId = sides.split.get(FolderSplitModel.INSTANCE_ID);
        String label = HOLD + sides.split.get(FolderSplitModel.ID);
        // One a restart of Hohenheim left behind.
        sides.operations.deleteSnapshot(sides.operations.holdPath(sides.source, label));
        String copy = sides.operations.hold(sides.source, label);
        try {
            sides.run(VolumeOperations.SplitStep.FILL, copy);
        } catch (RuntimeException failed) {
            String name = sides.split.get(FolderSplitModel.NAME);
            if (InstanceVolumes.declaredNamed(instanceId, name) == null) {
                try {
                    sides.toOperations.destroy(sides.target);
                    forget(instanceId, name);
                } catch (RuntimeException kept) {
                    failed.addSuppressed(kept);
                }
            }
            throw failed;
        } finally {
            try {
                sides.operations.deleteSnapshot(copy);
            } catch (RuntimeException kept) {
                Blast.log("VOLUMES: the copy a split read,", copy, "could not be removed -", kept.getMessage());
            }
        }
    }

    // -- handing over between releases --------------------------------------------------------------------------------

    /** @return whether the app's files change place between a release of these settings and one of those */
    public static boolean handsOver(int instanceId, @NonNull Map<String, Object> from,
                                    @NonNull Map<String, Object> to) {
        for (Row split : openOf(instanceId)) {
            Sides sides = Sides.of(split);
            if (mounted(sides, from) != mounted(sides, to)) return true;
        }
        return false;
    }

    /**
     * Hands each split folder's files to the side the next release reads, while no release runs, and compares them.
     *
     * @param from the settings of the release that wrote last, null when none serves: the split's own row then says it
     * @param to   those of the release about to start
     * @throws RuntimeException when a file did not arrive; that release must not start
     */
    public static void carry(int instanceId, @Nullable Map<String, Object> from, @NonNull Map<String, Object> to,
                             @NonNull Consumer<String> log) {
        for (Row split : openOf(instanceId)) {
            Sides sides = Sides.of(split);
            boolean wrote = from != null ? mounted(sides, from) : split.get(FolderSplitModel.SERVES_SINCE) != null;
            boolean reads = mounted(sides, to);
            if (wrote == reads) continue;
            long began = System.nanoTime();
            List<String> lacking;
            Map<String, FileSource.Found> files;
            if (reads) {
                sides.run(Boolean.TRUE.equals(split.get(FolderSplitModel.USED)) ? VolumeOperations.SplitStep.TAKE
                    : VolumeOperations.SplitStep.TAKE_FIRST, null);
                files = sides.folder();
                lacking = lacking(files, sides.volume());
            } else {
                sides.run(VolumeOperations.SplitStep.BACK, null);
                files = sides.volume();
                lacking = absent(files, sides.folder());
            }
            if (!lacking.isEmpty()) {
                throw Violations.ofForm(named(words(split, "volume_split_differs"), lacking));
            }
            List<String> changed = reads ? List.of() : changedSince(files, sides.folder());
            if (!changed.isEmpty()) {
                log.accept("WARNING: " + changed.size() + " files were changed in volume "
                    + split.get(FolderSplitModel.NAME) + "; the folder keeps its own of "
                    + String.join(", ", changed.subList(0, Math.min(NAMED, changed.size()))));
            }
            // Given back, no path is in the volume alone: what the folder loses from then on may go from it again.
            split.set(FolderSplitModel.USED, reads);
            if (reads) {
                split.set(FolderSplitModel.FILES, files.size());
                split.set(FolderSplitModel.BYTES, bytesOf(files));
            }
            Models.get(FolderSplitModel.class).save(split);
            log.accept("folder " + split.get(FolderSplitModel.FROM_NAME) + "/" + split.get(FolderSplitModel.BELOW)
                + (reads ? " handed to volume " : " given back what is new in volume ")
                + split.get(FolderSplitModel.NAME) + ": " + files.size() + " files, " + bytesOf(files)
                + " bytes compared in " + Duration.ofNanos(System.nanoTime() - began).toMillis() + " ms");
        }
    }

    /** Notes which side the release that just took the traffic writes. */
    public static void serves(int instanceId, @NonNull Map<String, Object> settings) {
        for (Row split : openOf(instanceId)) {
            boolean volume = mounted(Sides.of(split), settings);
            if (volume != (split.get(FolderSplitModel.SERVES_SINCE) != null)) {
                split.set(FolderSplitModel.SERVES_SINCE, volume ? Now.instant() : null);
                Models.get(FolderSplitModel.class).save(split);
            }
        }
    }

    private static boolean mounted(@NonNull Sides sides, @NonNull Map<String, Object> settings) {
        return settings.get(ApplicationReleases.VOLUME_MOUNTS) instanceof Map<?, ?> mounts
            && mounts.containsKey(sides.target);
    }

    private static @NonNull Map<String, Object> servingSettings(int instanceId) {
        Row serving = ApplicationReleases.ownedServing(instanceId);
        if (serving == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_serving_release"));
        }
        return ApplicationReleases.storedSettings(serving);
    }

    /** @return the files of the one that the other does not hold with the same size and time */
    private static @NonNull List<String> lacking(@NonNull Map<String, FileSource.Found> files,
                                                 @NonNull Map<String, FileSource.Found> in) {
        return files.values().stream().filter(file -> {
            FileSource.Found other = in.get(file.path());
            return other == null || other.size() != file.size() || !other.modified().equals(file.modified());
        }).map(FileSource.Found::path).sorted().toList();
    }

    /** @return the files of the one whose path the other does not hold at all */
    private static @NonNull List<String> absent(@NonNull Map<String, FileSource.Found> files,
                                                @NonNull Map<String, FileSource.Found> in) {
        return files.keySet().stream().filter(path -> !in.containsKey(path)).sorted().toList();
    }

    /** @return the files the volume holds with another content than the folder, written after the folder's */
    private static @NonNull List<String> changedSince(@NonNull Map<String, FileSource.Found> volume,
                                                      @NonNull Map<String, FileSource.Found> folder) {
        return lacking(volume, folder).stream().filter(path -> folder.containsKey(path)
            && volume.get(path).modified().compareTo(folder.get(path).modified()) > 0).toList();
    }

    private static long bytesOf(@NonNull Map<String, FileSource.Found> files) {
        return files.values().stream().mapToLong(FileSource.Found::size).sum();
    }

    // -- words --------------------------------------------------------------------------------------------------------

    /**
     * @return what a volume's page and read say of the open split it is the new side of, or, on the volume the folder
     *         lies in, of one that was cut off before the new volume was declared; of a kept one what the copies from before
     *         releases still hold; null without any
     */
    public static @Nullable Microcopy standing(@NonNull Row volume) {
        Row split = openFor(volume);
        if (split == null) {
            int instanceId = volume.get(InstanceVolumeModel.INSTANCE_ID);
            for (Row open : openOf(instanceId)) {
                if (Objects.equals(volume.get(InstanceVolumeModel.NAME), open.get(FolderSplitModel.FROM_NAME))
                        && InstanceVolumes.declaredNamed(instanceId, open.get(FolderSplitModel.NAME)) == null) {
                    return words(open, "volume_split_filling");
                }
            }
            SplitCopies left = SplitCopies.of(volume);
            return left == null ? null : left.words();
        }
        Instant since = split.get(FolderSplitModel.SERVES_SINCE);
        return since == null ? words(split, "volume_split_waits")
            : words(split, "volume_split_serves").withArg("since", since)
                .withArg("files", (Integer) split.get(FolderSplitModel.FILES))
                .withArg("bytes", (Long) split.get(FolderSplitModel.BYTES));
    }

    private static @NonNull Microcopy words(@NonNull Row split, @NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key)
            .withArg("name", String.valueOf((Object) split.get(FolderSplitModel.NAME)))
            .withArg("folder", split.get(FolderSplitModel.FROM_NAME) + "/" + split.get(FolderSplitModel.BELOW));
    }

    private static @NonNull Violations said(@NonNull Row split, @NonNull String key) {
        return Violations.ofForm(words(split, key));
    }

    private static @NonNull Microcopy named(@NonNull Microcopy words, @NonNull List<String> files) {
        return words.withArg("count", files.size())
            .withArg("files", String.join(", ", files.subList(0, Math.min(NAMED, files.size()))));
    }

    private static void event(int instanceId, @NonNull HohenheimActivityAction action, @NonNull String name) {
        History.event(Models.get(InstanceModel.class), instanceId,
            Change.fact(action, Map.of(HohenheimActivityAction.VOLUME_KEY, name)));
    }

    /** Where both sides of a split lie on their server: the folder's area and the new volume's, mostly the same. */
    private record Sides(@NonNull Row split, @NonNull Row server, StorageAreas.@NonNull Area area,
                         @NonNull VolumeOperations operations, @NonNull String source, StorageAreas.@NonNull Area to,
                         @NonNull VolumeOperations toOperations, @NonNull String target, @NonNull String mountedAt) {

        static @NonNull Sides of(@NonNull Row split) {
            int instanceId = split.get(FolderSplitModel.INSTANCE_ID);
            String from = split.get(FolderSplitModel.FROM_NAME);
            Row volume = InstanceVolumes.declaredNamed(instanceId, from);
            if (volume == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unknown").withArg("name", from));
            }
            Row server = WriteOnceFolders.serverOf(volume);
            InstanceVolumes.Located at = InstanceVolumes.locate(volume, server);
            String elsewhere = split.get(FolderSplitModel.AREA_ROOT);
            StorageAreas.Area to = elsewhere == null ? at.area() : StorageAreas.named(server, elsewhere);
            VolumeOperations operations = StorageAreas.operations(server, at.area());
            return new Sides(split, server, at.area(), operations, at.hostPath(), to,
                elsewhere == null ? operations : StorageAreas.operations(server, to),
                InstanceVolumes.pathOn(to, instanceId, split.get(FolderSplitModel.NAME)),
                String.valueOf((Object) volume.get(InstanceVolumeModel.CONTAINER_PATH)).replaceAll("/+$", "") + "/"
                    + split.get(FolderSplitModel.BELOW));
        }

        /** @return whether the volume lies on another area than the folder, so its files are a copy of their own */
        boolean elsewhere() {
            return !this.area.root().equals(this.to.root());
        }

        void run(VolumeOperations.@NonNull SplitStep step, @Nullable String copy) {
            this.operations.split(step, this.source, this.split.get(FolderSplitModel.BELOW), this.target, copy);
        }

        /** Gives the old folder these files of the volume as they are now. */
        void takeOver(@NonNull Row volume, @NonNull Set<String> paths) {
            if (paths.isEmpty()) return;
            try {
                WriteOnceFolders.copyInto(volume, paths, this.operations, this.source,
                    this.split.get(FolderSplitModel.BELOW));
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
        }

        /** @return the files of the old folder as it stands, by path */
        @NonNull Map<String, FileSource.Found> folder() {
            return files(this.operations, this.source, this.split.get(FolderSplitModel.BELOW));
        }

        /** @return the files of the volume as it stands, by path */
        @NonNull Map<String, FileSource.Found> volume() {
            return files(this.toOperations, this.target, null);
        }

        private static @NonNull Map<String, FileSource.Found> files(@NonNull VolumeOperations operations,
                                                                    @NonNull String hostPath, @Nullable String below) {
            try {
                Map<String, FileSource.Found> files = new HashMap<>();
                for (WriteOnceFolders.Stands entry : WriteOnceFolders.listing(operations, hostPath, below,
                        InsideFolders.NONE)) {
                    if (!entry.found().path().endsWith("/")) files.put(entry.found().path(), entry.found());
                }
                return files;
            } catch (BackupStorages.Failure refused) {
                throw Violations.ofForm(refused.words());
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
        }
    }
}
