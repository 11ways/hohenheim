package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.DatabaseEngine;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;

/**
 * Which folders and sockets of this machine an address may name.
 *
 * AIDEV-NOTE: Hohenheim's own user reads its settings, its keyring, its database and every app's files, and its groups
 * open the container engines, so a path a person types lends that person Hohenheim's own rights. A folder is therefore
 * admitted by where it is: under a storage area or the volume root, or in the web folder everybody is served anyway;
 * never one that is, holds or lies in a place of Hohenheim itself ({@link #ownPlaces}), whatever area it is on. A
 * socket is admitted where a folder is, or when everybody on the machine may open it, so Hohenheim lends nothing; an
 * engine's never. Links are followed before anything is judged, and what is served judges again ({@link Fence}),
 * because a link can change later.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostPlaces {

    /** The folder of the working directory that holds the panel's own public files. */
    private static final String WEB_FOLDER = "public";

    /** What this machine keeps where; a test names its scratch folders. */
    public interface Machine {

        /** @return the storage areas' folders, each of whose subfolders may be served */
        default @NonNull List<String> areas() {
            return StorageAreas.allRoots();
        }

        /** @return the places of Hohenheim itself, links followed */
        default @NonNull List<Path> own() {
            return ownPlaces();
        }
    }

    /** The seam behind both: the storage areas on record, and where this process keeps its own. */
    public static final PlatformSeam<Machine> MACHINE = PlatformSeam.withDefault(Machine.class, new Machine() { });

    private HostPlaces() {
    }

    /**
     * What a served folder stays within, links followed.
     *
     * @param root   the real folder that admitted it
     * @param closed the real places of Hohenheim itself that {@code root} does not lie in by design
     */
    public record Fence(@NonNull Path root, @NonNull List<Path> closed) {

        /** @return whether a real path lies below the root and neither is, holds nor lies in a closed place */
        public boolean admits(@NonNull Path real) {
            return real.startsWith(this.root) && !real.equals(this.root)
                && this.closed.stream().noneMatch(place -> real.startsWith(place) || place.startsWith(real));
        }

        /**
         * @return whether a real file may be served from the real folder {@code top}: it lies in it, and is no recovery
         *         archive, which holds the database and the keyring wherever a storage, deleted since or not, left it
         */
        public boolean serves(@NonNull Path top, @NonNull Path file) {
            return this.admits(top) && file.startsWith(top) && !ControlPlaneBackups.isArchive(file);
        }
    }

    /** @return what keeps the folder where it may be, null when an address may not serve it */
    public static @Nullable Fence fenceOf(@NonNull String folder) {
        Path real = real(folder);
        if (real == null) {
            return null;
        }
        List<Path> closed = MACHINE.require().own();
        for (Path open : List.of(Path.of(VolumeBackends.volumeRoot()), Path.of(WEB_FOLDER))) {
            // Both lie among Hohenheim's own places by default; a place that lies in THEM stays closed.
            Path root = resolved(open);
            Fence fence = new Fence(root, closed.stream()
                .filter(place -> root.equals(place) || !root.startsWith(place)).toList());
            if (fence.admits(real)) {
                return fence;
            }
        }
        for (String root : MACHINE.require().areas()) {
            Fence fence = new Fence(resolved(Path.of(root)), closed);
            if (fence.admits(real)) {
                return fence;
            }
        }
        return null;
    }

    /** @return why an address may not serve the folder, null when it may */
    public static @Nullable Microcopy folderRefusal(@NonNull String folder) {
        return fenceOf(folder) != null ? null
            : HohenheimMicrocopy.VIOLATIONS.of("static_folder_closed").withArg("folder", folder);
    }

    /** @return why an address may not forward to the socket as it is now, null when it may */
    public static @Nullable Microcopy socketRefusal(@NonNull String socket) {
        Path real = real(socket);
        if (real != null && !isEngine(real) && (openToEverybody(real) || fenceOf(socket) != null)) {
            return null;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("upstream_socket_closed").withArg("socket", socket);
    }

    /** @return whether something is at the typed path now, links followed */
    public static boolean isThere(@NonNull String typed) {
        Path real = real(typed);
        return real != null && Files.exists(real);
    }

    private static boolean isEngine(@NonNull Path real) {
        return real.equals(resolved(Path.of(DockerClient.DEFAULT_SOCKET)))
            || real.equals(resolved(Path.of(IncusEndpoint.LOCAL_SOCKET)));
    }

    /** Whether any user of the machine may reach the socket and open it: what cannot be read is not open. */
    private static boolean openToEverybody(@NonNull Path real) {
        try {
            for (Path folder = real.getParent(); folder != null; folder = folder.getParent()) {
                if (!Files.getPosixFilePermissions(folder).contains(PosixFilePermission.OTHERS_EXECUTE)) {
                    return false;
                }
            }
            return Files.getPosixFilePermissions(real).contains(PosixFilePermission.OTHERS_WRITE);
        } catch (IOException | UnsupportedOperationException unread) {
            return false;
        }
    }

    /**
     * The places of Hohenheim itself: what it runs from, its settings, keyring, database and data, and where it builds
     * its recovery archives and keeps backups on a storage area. An archive kept anywhere else is known by its name
     * ({@link Fence#serves}).
     */
    private static @NonNull List<Path> ownPlaces() {
        List<Path> places = new ArrayList<>();
        places.add(resolved(Path.of("")));
        places.add(resolved(ServerZenitRuntime.SETTINGS_ROOT));
        places.add(resolved(ControlPlaneBackups.keyringFile()));
        places.add(resolved(DataDirectory.path()));
        places.add(resolved(ControlPlaneBackups.stagingDirectory()));
        if (DatabaseEngine.forUrl(HohenheimDatabase.resolution().url()) == DatabaseEngine.SQLITE) {
            places.add(resolved(ControlPlaneBackups.databaseFile()));
        }
        for (String area : StorageAreas.allRoots()) {
            places.add(resolved(Path.of(area, PrivilegedHelper.BACKUPS_FOLDER)));
            places.add(resolved(Path.of(area, PrivilegedHelper.STAGING_FOLDER)));
        }
        return places;
    }

    /** @return the real path of a typed one, relative ones from the working directory; null for no path at all */
    private static @Nullable Path real(@NonNull String typed) {
        try {
            return typed.isBlank() ? null : resolved(Path.of(typed.strip()));
        } catch (InvalidPathException none) {
            return null;
        }
    }

    /** The path with its links followed as far as it exists, the rest as written. */
    private static @NonNull Path resolved(@NonNull Path path) {
        Path whole = path.toAbsolutePath().normalize();
        for (Path there = whole; there != null; there = there.getParent()) {
            try {
                return there.toRealPath().resolve(there.relativize(whole)).normalize();
            } catch (IOException absent) {
                // Not there, or not readable: its parent says where it would be.
            }
        }
        return whole;
    }
}
