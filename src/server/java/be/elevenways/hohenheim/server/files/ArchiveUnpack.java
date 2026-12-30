package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.PermissionBits;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.server.io.BoundedZip;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.zip.ZipException;

/**
 * THE judgement of an archive unpacked into a folder: a first pass over the whole archive refuses it before a byte
 * is written, and the second pass hands a driver the entries the first one admitted, named below the folder.
 *
 * AIDEV-NOTE: what the first pass refuses, the whole archive with it: an entry naming an absolute path or a
 * {@code ..} part (or a NUL), an entry passing through a link the archive made or through anything in the folder that
 * is not a real directory, a path the archive names both as a link and as a folder, a hard link, a name the tree
 * cannot hold, a file or link where a managed configuration file's folder is, a zip entry that is not what the zip's
 * directory states of it (its size and CRC-32), and past the declared limits (entries,
 * one entry's bytes, all of them together, counted as the archive is read: a zip as it inflates, a tar's every byte,
 * headers included). What it leaves out and counts: device nodes, FIFOs and sockets, every link where the tree keeps
 * none, and a link it cannot prove to stay inside the folder (an absolute one, one climbing out of the folder, one
 * whose target passes or names another link, the archive's or the folder's); the archive's own copy of a managed
 * configuration file is left out and NAMED, so a world archive whose config folder holds one unpacks the rest of that
 * folder (found on the fresh-install rehearsal 2026-11-30: a Fabric world refused whole for config/paper-global.yml).
 * AIDEV-NOTE: a link that climbs but stays inside the folder is kept, and one that leaves it is left out instead of
 * refusing the archive (found on the Merlina migration 2026-12-04: every node_modules/.bin link is ../pkg/bin/x and
 * node-gyp leaves an absolute link to python3, so no Node site's archive unpacked). A link not written reaches
 * nothing; what stays refused is writing THROUGH a link.
 * A setuid, setgid or sticky bit is never written. A directory the folder holds already
 * gets no entry, so it keeps its owner and mode; one the archive makes is given before anything inside it. A FILE
 * entry replaces a file or link at its path; one meeting a folder there fails the write at that entry instead of
 * deleting the folder (Docker's noOverwriteDirNonDir), and a pass that fails part way leaves what it wrote, and says
 * how much that was.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ArchiveUnpack {

    /**
     * What the first pass found: what the second pass writes.
     *
     * @param managed   the archive's entries left out because a managed configuration file is at their path, below the
     *                  folder
     * @param leftLinks the links left out because they cannot be proven to stay inside the folder, each by its place
     *                  among the archive's entries (the first is 1): a path may be named twice
     */
    record Plan(@NonNull ArchiveFormat format, @NonNull String folder, int files, int folders, int links,
                int leftOut, long bytes, @NonNull Set<String> createdFolders, @NonNull List<String> managed,
                @NonNull Set<Integer> leftLinks) {
    }

    /**
     * A link of the archive as the first pass read it.
     *
     * @param ordinal its place among the archive's entries, the first being 1
     * @param walk    the paths below the folder its target passes, null for a target that leaves the folder
     */
    private record Link(int ordinal, @NonNull String path, @Nullable List<String> walk) {
    }

    /** Asks what the folder's tree holds at an absolute path: lstat, never through a link. */
    @FunctionalInterface
    interface Probe {
        @Nullable FilesystemNodeKind kindAt(@NonNull String absolute);
    }

    private final @NonNull ArchiveFormat format;
    private final BoundedZip.@NonNull Limits limits;
    private final @NonNull String folder;
    private final boolean keepsLinks;
    private final @NonNull Predicate<String> takesName;
    private final @NonNull Set<String> managed;
    private final @NonNull List<String> managedFolders;

    /**
     * @param folder    the absolute folder the archive is unpacked into, already contained
     * @param takesName whether the tree holds a file or folder of that name
     * @param managed   the absolute paths of the app's managed configuration files
     * @param managedFolders the absolute folders the app mounts that Hohenheim alone writes: no entry lands in one
     */
    ArchiveUnpack(@NonNull ArchiveFormat format, BoundedZip.@NonNull Limits limits,
                  @NonNull String folder, boolean keepsLinks, @NonNull Predicate<String> takesName,
                  @NonNull Set<String> managed, @NonNull List<String> managedFolders) {
        this.format = format;
        this.limits = limits;
        this.folder = folder;
        this.keepsLinks = keepsLinks;
        this.takesName = takesName;
        this.managed = managed;
        this.managedFolders = managedFolders;
    }

    /** @return the archive's entries read once more, under the limits the unpack judges them by */
    @FunctionalInterface
    interface Pass {
        ArchiveTree.@NonNull Reader open(BoundedZip.@NonNull Limits limits) throws IOException;
    }

    /**
     * The first pass.
     *
     * @throws Violations naming the first entry refused, or the limit passed
     */
    @NonNull Plan check(@NonNull Pass pass, @NonNull Probe probe) {
        Set<String> links = new HashSet<>();
        List<Link> judged = new ArrayList<>();
        Set<String> folders = new LinkedHashSet<>();
        List<String> placed = new ArrayList<>();
        int files = 0;
        int linked = 0;
        int leftOut = 0;
        List<String> managedLeft = new ArrayList<>();
        int entries = 0;
        long bytes = 0;
        try (ArchiveTree.Reader reader = pass.open(this.limits)) {
            ArchiveTree.Entry entry;
            while ((entry = reader.next()) != null) {
                if (++entries > this.limits.maxEntries()) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_too_many")
                        .withArg("count", this.limits.maxEntries()));
                }
                String path = relative(entry.path());
                if (path == null) {
                    continue;
                }
                if (entry.kind() == Tar.Kind.OTHER || (entry.kind() == Tar.Kind.SYMLINK && !this.keepsLinks)) {
                    leftOut++;
                    continue;
                }
                if (entry.kind() == Tar.Kind.HARDLINK) {
                    throw refused("files_archive_hard_link", path);
                }
                if (entry.kind() != Tar.Kind.DIRECTORY && this.managed.contains(this.absolute(path))) {
                    managedLeft.add(path);
                    continue;
                }
                this.requireAdmitted(path, links, entry.kind() == Tar.Kind.DIRECTORY);
                for (String parent = parentOf(path); parent != null; parent = parentOf(parent)) {
                    folders.add(parent);
                }
                switch (entry.kind()) {
                    case DIRECTORY -> folders.add(path);
                    case SYMLINK -> {
                        links.add(path);
                        judged.add(new Link(entries, path, walkOf(path, entry.linkTarget())));
                    }
                    case FILE -> {
                        if (entry.size() < 0 || entry.size() > this.limits.maxEntryBytes()) {
                            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_entry_too_large")
                                .withArg("entry", path).withArg("bytes", this.limits.maxEntryBytes()));
                        }
                        bytes += entry.size();
                        if (bytes > this.limits.maxUnpackedBytes()) {
                            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_too_large")
                                .withArg("bytes", this.limits.maxUnpackedBytes()));
                        }
                        if (this.format == ArchiveFormat.ZIP) {
                            requireHolds(reader.body(), path);
                        }
                        files++;
                        placed.add(path);
                    }
                    case HARDLINK, OTHER -> throw new IllegalStateException("judged above");
                }
            }
        } catch (BoundedZip.LimitException limit) {
            throw Violations.ofForm(switch (limit.limit()) {
                case ENTRIES -> HohenheimMicrocopy.VIOLATIONS.of("files_archive_too_many")
                    .withArg("count", this.limits.maxEntries());
                case ENTRY_BYTES -> HohenheimMicrocopy.VIOLATIONS.of("files_archive_entry_too_large")
                    .withArg("entry", "").withArg("bytes", this.limits.maxEntryBytes());
                case UNPACKED_BYTES -> HohenheimMicrocopy.VIOLATIONS.of("files_archive_too_large")
                    .withArg("bytes", this.limits.maxUnpackedBytes());
            });
        } catch (IOException | UncheckedIOException broken) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_broken"));
        }
        // A path is a folder of the archive or a link of it, never both: what lies below it would be written through it.
        for (String link : links) {
            if (folders.contains(link)) {
                throw refused("files_archive_escapes", link);
            }
        }
        Set<String> created = this.created(folders, probe);
        // A link is written when every path its target passes is no link, the archive's or the folder's: only then is
        // where it leads known. Any other is left out, which reaches nothing.
        Map<String, Boolean> heldLinks = new HashMap<>();
        Set<Integer> leftLinks = new HashSet<>();
        for (Link link : judged) {
            if (link.walk() == null || this.meetsLink(link.walk(), links, folders, created, probe, heldLinks)) {
                leftLinks.add(link.ordinal());
                leftOut++;
            } else {
                placed.add(link.path());
                linked++;
            }
        }
        // An entry never lands on a link already there: a file written there would land wherever the link points.
        for (String path : placed) {
            String parent = parentOf(path);
            // Below a folder the archive makes, nothing is there yet: no question is asked.
            if ((parent == null || !created.contains(parent))
                    && probe.kindAt(this.absolute(path)) == FilesystemNodeKind.SYMLINK) {
                throw refused("files_archive_escapes", path);
            }
        }
        return new Plan(this.format, this.folder, files, created.size(), linked, leftOut, bytes, created,
            List.copyOf(managedLeft), Set.copyOf(leftLinks));
    }

    /** @return the folders the archive makes; one the tree holds as anything but a real directory refuses */
    private @NonNull Set<String> created(@NonNull Set<String> folders, @NonNull Probe probe) {
        Map<String, Boolean> made = new TreeMap<>();
        for (String folder : folders) {
            made.put(folder, false);
        }
        for (Map.Entry<String, Boolean> folder : made.entrySet()) {
            String parent = parentOf(folder.getKey());
            // Below a folder the archive makes, nothing is there yet: no question is asked.
            if (parent != null && Boolean.TRUE.equals(made.get(parent))) {
                folder.setValue(true);
                continue;
            }
            FilesystemNodeKind there = probe.kindAt(this.absolute(folder.getKey()));
            if (there == null) {
                folder.setValue(true);
            } else if (there != FilesystemNodeKind.DIRECTORY) {
                throw refused("files_archive_escapes", folder.getKey());
            }
        }
        Set<String> created = new LinkedHashSet<>();
        made.forEach((folder, makes) -> {
            if (makes) {
                created.add(folder);
            }
        });
        return created;
    }

    /**
     * The second pass: the admitted entries named below the folder, every folder the archive makes given before what
     * it holds and once, and the folders already there given not at all.
     */
    ArchiveTree.@NonNull Reader entries(@NonNull Plan plan, @NonNull Pass pass) throws IOException {
        ArchiveTree.Reader reader = pass.open(this.limits);
        Set<String> given = new HashSet<>();
        List<ArchiveTree.Entry> pending = new ArrayList<>();
        int[] ordinal = {0};
        return new ArchiveTree.Reader() {
            private ArchiveTree.@Nullable Entry current;

            @Override
            public ArchiveTree.@Nullable Entry next() throws IOException {
                while (pending.isEmpty()) {
                    ArchiveTree.Entry entry = reader.next();
                    if (entry == null) {
                        this.current = null;
                        return null;
                    }
                    ordinal[0]++;
                    String path = relative(entry.path());
                    if (path == null || entry.kind() == Tar.Kind.OTHER
                            || (entry.kind() == Tar.Kind.SYMLINK && !ArchiveUnpack.this.keepsLinks)
                            || plan.managed().contains(path)) {
                        continue;
                    }
                    List<String> parents = new ArrayList<>();
                    for (String parent = parentOf(path); parent != null; parent = parentOf(parent)) {
                        parents.addFirst(parent);
                    }
                    for (String parent : parents) {
                        if (plan.createdFolders().contains(parent) && given.add(parent)) {
                            pending.add(new ArchiveTree.Entry(parent, Tar.Kind.DIRECTORY, 0, 0755, 0, ""));
                        }
                    }
                    // A link left out still had its folder counted as made: the folder is made, the link is not.
                    if (entry.kind() == Tar.Kind.SYMLINK && plan.leftLinks().contains(ordinal[0])) {
                        continue;
                    }
                    if (entry.kind() == Tar.Kind.DIRECTORY) {
                        if (plan.createdFolders().contains(path) && given.add(path)) {
                            pending.add(new ArchiveTree.Entry(path, Tar.Kind.DIRECTORY, 0,
                                PermissionBits.unpacked(entry.mode()), entry.modified(), ""));
                        }
                        continue;
                    }
                    pending.add(new ArchiveTree.Entry(path, entry.kind(), entry.size(),
                        PermissionBits.unpacked(entry.mode()), entry.modified(), entry.linkTarget()));
                }
                this.current = pending.removeFirst();
                return this.current;
            }

            @Override
            public @NonNull InputStream body() {
                return reader.body();
            }

            @Override
            public void close() throws IOException {
                reader.close();
            }
        };
    }

    /**
     * @return the entry's path below the folder, {@code .} parts dropped; null for the folder itself
     * @throws Violations {@code files_archive_escapes} for an absolute path, a {@code ..} part or a NUL
     */
    private static @Nullable String relative(@NonNull String name) {
        List<String> parts = partsOf(name, name);
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    /**
     * @return the parts of an archive name below the folder, as {@link Tar#segmentsOf} reads them
     * @throws Violations {@code files_archive_escapes} naming {@code path} for a name Tar refuses
     */
    private static @NonNull List<String> partsOf(@NonNull String name, @NonNull String path) {
        try {
            return Tar.segmentsOf(name);
        } catch (IOException escapes) {
            throw refused("files_archive_escapes", path);
        }
    }

    /**
     * Refuses a path below a link the archive made, a name the tree cannot hold, or a file or link where a managed
     * file's folder is (a directory there is that folder itself, written into as any other).
     */
    private void requireAdmitted(@NonNull String path, @NonNull Set<String> links, boolean directory) {
        for (String parent = parentOf(path); parent != null; parent = parentOf(parent)) {
            if (links.contains(parent)) {
                throw refused("files_archive_escapes", path);
            }
        }
        for (String part : path.split("/")) {
            if (!this.takesName.test(part)) {
                throw refused("files_archive_name_refused", path);
            }
        }
        String absolute = this.absolute(path);
        // Every entry, a folder too: one written at a folder Hohenheim alone writes, or below it, changes that folder.
        for (String held : this.managedFolders) {
            if (absolute.equals(held) || absolute.startsWith(held + "/")) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_archive_managed_folder")
                    .withArg("entry", path).withArg("folder", held));
            }
        }
        if (directory) {
            return;
        }
        for (String held : this.managed) {
            if (held.startsWith(absolute + "/")) {
                throw refused("files_archive_managed", path);
            }
        }
    }

    /**
     * The paths below the folder a link's target passes, the last being what it names, read part by part: a
     * {@code ..} leaves the path before it, which is where the tree leads too once no path passed is a link.
     *
     * @return null for a target that is absolute or climbs out of the folder; no path for one naming the folder itself
     * @throws Violations {@code files_archive_escapes} for an empty target or one holding a NUL
     */
    private static @Nullable List<String> walkOf(@NonNull String path, @NonNull String target) {
        if (target.isEmpty() || target.indexOf('\0') >= 0) {
            throw refused("files_archive_escapes", path);
        }
        if (target.startsWith("/")) {
            return null;
        }
        List<String> at = new ArrayList<>(List.of(path.split("/")));
        at.removeLast();
        List<String> walk = new ArrayList<>();
        for (String part : target.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (at.isEmpty()) {
                    return null;
                }
                at.removeLast();
            } else {
                at.add(part);
                walk.add(String.join("/", at));
            }
        }
        return walk;
    }

    /**
     * @param heldLinks what the folder was already asked, by path: several links pass the same folders
     * @return whether a path of the walk is a link of the archive or one the folder holds
     */
    private boolean meetsLink(@NonNull List<String> walk, @NonNull Set<String> links, @NonNull Set<String> folders,
                              @NonNull Set<String> created, @NonNull Probe probe,
                              @NonNull Map<String, Boolean> heldLinks) {
        for (String at : walk) {
            if (links.contains(at)) {
                return true;
            }
            // A folder of the archive is a real directory or new (created), and below a new one nothing is there yet.
            if (folders.contains(at) || belowAny(at, created)) {
                continue;
            }
            if (heldLinks.computeIfAbsent(at,
                    asked -> probe.kindAt(this.absolute(asked)) == FilesystemNodeKind.SYMLINK)) {
                return true;
            }
        }
        return false;
    }

    private static boolean belowAny(@NonNull String path, @NonNull Set<String> folders) {
        for (String parent = parentOf(path); parent != null; parent = parentOf(parent)) {
            if (folders.contains(parent)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuses a zip holding an entry that is not what the zip's directory states of it, its size included: that size is
     * what the tree writes a file by.
     */
    private static void requireHolds(@NonNull InputStream body, @NonNull String path) throws IOException {
        try {
            body.transferTo(OutputStream.nullOutputStream());
        } catch (ZipException damaged) {
            throw refused("files_archive_broken_entry", path);
        }
    }

    private @NonNull String absolute(@NonNull String path) {
        return this.folder.endsWith("/") ? this.folder + path : this.folder + "/" + path;
    }

    private static @Nullable String parentOf(@NonNull String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? null : path.substring(0, slash);
    }

    private static @NonNull Violations refused(@NonNull String key, @NonNull String entry) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(key).withArg("entry", entry));
    }
}
