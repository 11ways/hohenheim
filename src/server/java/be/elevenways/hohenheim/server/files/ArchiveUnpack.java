package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.util.ArchiveTree;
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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * THE judgement of an archive unpacked into a folder: a first pass over the whole archive refuses it before a byte
 * is written, and the second pass hands a driver the entries the first one admitted, named below the folder.
 *
 * AIDEV-NOTE: what the first pass refuses, the whole archive with it: an entry naming an absolute path or a
 * {@code ..} part (or a NUL), a link that is absolute, climbs at all or names its target through a link (the archive's
 * or the folder's), an entry passing through a link the archive made or through anything in the folder that is not a
 * real directory, a hard link, a name the tree cannot hold, a file or link where a managed configuration file's folder
 * is, and past the declared limits (entries, one entry's bytes, all of them together, counted as the archive is read:
 * a zip as it inflates, a tar's every byte, headers included). What it leaves out and counts: device nodes, FIFOs and
 * sockets, and every link where the tree keeps none; the archive's own copy of a managed configuration file is left
 * out and NAMED, so a world archive whose config folder holds one unpacks the rest of that folder (found on the
 * fresh-install rehearsal 2026-11-30: a Fabric world refused whole for config/paper-global.yml).
 * where the tree keeps none. A setuid, setgid or sticky bit is never written. A directory the folder holds already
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
     * @param managed the archive's entries left out because a managed configuration file is at their path, below the
     *                folder
     */
    record Plan(@NonNull ArchiveFormat format, @NonNull String folder, int files, int folders, int links,
                int leftOut, long bytes, @NonNull Set<String> createdFolders, @NonNull List<String> managed) {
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

    /**
     * @param folder    the absolute folder the archive is unpacked into, already contained
     * @param takesName whether the tree holds a file or folder of that name
     * @param managed   the absolute paths of the app's managed configuration files
     */
    ArchiveUnpack(@NonNull ArchiveFormat format, BoundedZip.@NonNull Limits limits,
                  @NonNull String folder, boolean keepsLinks, @NonNull Predicate<String> takesName,
                  @NonNull Set<String> managed) {
        this.format = format;
        this.limits = limits;
        this.folder = folder;
        this.keepsLinks = keepsLinks;
        this.takesName = takesName;
        this.managed = managed;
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
        Map<String, String> targets = new TreeMap<>();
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
                        targets.put(path, requireLinkInside(path, entry.linkTarget()));
                        links.add(path);
                        placed.add(path);
                        linked++;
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
                            requireHolds(reader.body(), entry.size(), path);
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
        // A link may name only what lies below its own folder, never through a link the archive or the folder holds.
        targets.forEach((link, target) -> {
            for (String prefix = target; prefix != null; prefix = parentOf(prefix)) {
                if (links.contains(prefix) || (!folders.contains(prefix)
                        && probe.kindAt(this.absolute(prefix)) == FilesystemNodeKind.SYMLINK)) {
                    throw refused("files_archive_escapes", link);
                }
            }
        });
        Set<String> created = this.created(folders, probe);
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
            List.copyOf(managedLeft));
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
                    if (entry.kind() == Tar.Kind.DIRECTORY) {
                        if (plan.createdFolders().contains(path) && given.add(path)) {
                            pending.add(new ArchiveTree.Entry(path, Tar.Kind.DIRECTORY, 0, entry.mode() & 0777,
                                entry.modified(), ""));
                        }
                        continue;
                    }
                    pending.add(new ArchiveTree.Entry(path, entry.kind(), entry.size(), entry.mode() & 0777,
                        entry.modified(), entry.linkTarget()));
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
        if (directory) {
            return;
        }
        String absolute = this.absolute(path);
        for (String held : this.managed) {
            if (held.startsWith(absolute + "/")) {
                throw refused("files_archive_managed", path);
            }
        }
    }

    /**
     * Refuses a link that is absolute or climbs at all: one names only what lies below its own folder, read part by
     * part (a {@code ..} through an earlier link would resolve where a lexical walk does not look).
     *
     * @return the path below the folder the link names
     */
    private static @NonNull String requireLinkInside(@NonNull String path, @NonNull String target) {
        if (target.isEmpty()) {
            throw refused("files_archive_escapes", path);
        }
        List<String> at = new ArrayList<>(List.of(path.split("/")));
        at.removeLast();
        at.addAll(partsOf(target, path));
        if (at.isEmpty()) {
            throw refused("files_archive_escapes", path);
        }
        return String.join("/", at);
    }

    /** Refuses a zip entry whose header claims other bytes than it inflates to: its size is what a tar entry says. */
    private static void requireHolds(@NonNull InputStream body, long claimed, @NonNull String path) throws IOException {
        long held = body.transferTo(OutputStream.nullOutputStream());
        if (held != claimed) {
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
