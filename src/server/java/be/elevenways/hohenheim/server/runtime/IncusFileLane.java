package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusSftp;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.PermissionBits;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.server.io.UnpackBudget;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * The file lane of {@link IncusInstanceRuntime}: an instance's whole filesystem through the daemon's own SFTP
 * endpoint, on a running or stopped container and through a virtual machine's agent.
 *
 * AIDEV-NOTE: the daemon's sftp server works inside the guest's own mount namespace, so a link resolves inside the
 * guest and never onto the host; the service's containment walk still sees every link first. Owner and mode are
 * kept as the Docker lane keeps them: a written file and a new folder land owned as the folder they go into, a
 * written file carries the mode it is given, a new folder 0755.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusFileLane {

    /** The mode a folder the file manager creates gets. */
    private static final int DIRECTORY_MODE = 0755;

    /** What a tree read of the guest's root is named, which has no name of its own. */
    private static final String ROOT_TREE_NAME = "root";

    private final @NonNull IncusClient incus;

    IncusFileLane(@NonNull IncusClient incus) {
        this.incus = incus;
    }

    /** One SFTP session's work. */
    @FunctionalInterface
    private interface SessionWork<T> {
        T run(@NonNull IncusSftp sftp) throws IOException;
    }

    /** Runs {@code work} on a session of its own; a guest out of reach is the worded refusal. */
    private <T> T session(@NonNull String handle, @NonNull SessionWork<T> work) throws IOException {
        IncusSftp sftp = GuestUnreachable.asking(handle, () -> IncusSftp.open(this.incus, handle));
        try (sftp) {
            return work.run(sftp);
        }
    }

    // -- reads ------------------------------------------------------------------

    @NonNull List<InstanceFileSupport.Entry> listDirectory(@NonNull String handle, @NonNull String path,
                                                           int maxEntries) throws IOException {
        return this.session(handle, sftp -> {
            List<InstanceFileSupport.Entry> entries = new ArrayList<>();
            for (IncusSftp.Named child : sftp.list(path, maxEntries)) {
                entries.add(entryOf(child.name(), child.attributes()));
            }
            return entries;
        });
    }

    InstanceFileSupport.@NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        return this.session(handle, sftp -> entryOf(PosixPaths.nameOf(path), sftp.lstat(path)));
    }

    byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes) throws IOException {
        return this.readFileThrough(handle, path, maxBytes, InputStream::readAllBytes);
    }

    long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
            throws IOException {
        return StreamRead.intoFile(out, reading -> this.readFileThrough(handle, path, maxBytes, reading));
    }

    <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                          @NonNull StreamRead<T> reading) throws IOException {
        return this.session(handle, sftp -> {
            try (InputStream in = sftp.openRead(path)) {
                return reading.read(capped(in, maxBytes));
            }
        });
    }

    /**
     * Every entry below {@code directory}, folders before what they hold, named from the folder's own name down;
     * links stay links.
     *
     * AIDEV-NOTE: the tree is walked as the reader reads it, one answer of one directory at a time, never listed whole
     * first: a guest's "/" holds millions of entries. It is bounded as the Docker lane's tar of the same tree is, by
     * the bytes the tree takes as a tar stream ({@link Tar#entryBytes}) against the caller's {@code maxBytes}, and
     * refused the same way ({@link Http11.BodyCapExceededException}, which the file service words); each request
     * carries the session's deadline, as the tar's read carries the daemon's.
     */
    <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                   InstanceFileSupport.@NonNull TreeRead<T> reading) throws IOException {
        return this.session(handle, sftp -> {
            String name = "/".equals(directory) ? ROOT_TREE_NAME : PosixPaths.nameOf(directory);
            try (TreeWalk walk = new TreeWalk(sftp, directory, name, sftp.lstat(directory), maxBytes)) {
                return reading.read(walk);
            }
        });
    }

    /** A tree read as it is walked: one open directory per level, one file's body at a time, on one session. */
    private static final class TreeWalk implements ArchiveTree.Reader {

        /** One directory being listed: where it is, its name in the tree, the answer being handed out. */
        private static final class Level {
            private final IncusSftp.@NonNull Directory listing;
            private final @NonNull String source;
            private final @NonNull String name;
            private @NonNull Iterator<IncusSftp.Named> batch = Collections.emptyIterator();

            private Level(IncusSftp.@NonNull Directory listing, @NonNull String source, @NonNull String name) {
                this.listing = listing;
                this.source = source;
                this.name = name;
            }
        }

        private final @NonNull IncusSftp sftp;
        private final @NonNull String root;
        private final @NonNull String rootName;
        private final IncusSftp.@NonNull Attributes rootAttributes;
        private final long maxBytes;
        private final Deque<Level> levels = new ArrayDeque<>();
        private boolean started;
        private long total;
        private @Nullable String current;
        private @Nullable InputStream open;

        private TreeWalk(@NonNull IncusSftp sftp, @NonNull String root, @NonNull String rootName,
                         IncusSftp.@NonNull Attributes rootAttributes, long maxBytes) {
            this.sftp = sftp;
            this.root = root;
            this.rootName = rootName;
            this.rootAttributes = rootAttributes;
            this.maxBytes = maxBytes;
        }

        @Override
        public ArchiveTree.@Nullable Entry next() throws IOException {
            this.closeOpen();
            if (!this.started) {
                this.started = true;
                ArchiveTree.Entry entry = this.counted(new ArchiveTree.Entry(this.rootName, Tar.Kind.DIRECTORY, 0,
                    this.rootAttributes.mode() & 07777, this.rootAttributes.modified(), ""), this.root);
                this.levels.push(new Level(this.sftp.openDirectory(this.root), this.root, this.rootName));
                return entry;
            }
            Level level;
            while ((level = this.levels.peek()) != null) {
                if (!level.batch.hasNext()) {
                    List<IncusSftp.Named> batch = level.listing.next();
                    if (batch == null) {
                        this.levels.pop();
                        level.listing.close();
                    } else {
                        level.batch = batch.iterator();
                    }
                    continue;
                }
                IncusSftp.Named child = level.batch.next();
                String source = child(level.source, child.name());
                String path = level.name + "/" + child.name();
                IncusSftp.Attributes attributes = child.attributes();
                int mode = attributes.mode() & 07777;
                switch (attributes.kind()) {
                    case FILE -> {
                        return this.counted(new ArchiveTree.Entry(path, Tar.Kind.FILE, attributes.size(), mode,
                            attributes.modified(), ""), source);
                    }
                    case DIRECTORY -> {
                        ArchiveTree.Entry entry = this.counted(new ArchiveTree.Entry(path, Tar.Kind.DIRECTORY, 0,
                            mode, attributes.modified(), ""), source);
                        this.levels.push(new Level(this.sftp.openDirectory(source), source, path));
                        return entry;
                    }
                    case SYMLINK -> {
                        return this.counted(new ArchiveTree.Entry(path, Tar.Kind.SYMLINK, 0, mode,
                            attributes.modified(), this.sftp.readLink(source)), source);
                    }
                    case OTHER -> {
                        // A device, socket or pipe holds no bytes a tree could carry.
                    }
                }
            }
            return null;
        }

        /** @throws Http11.BodyCapExceededException once the tree takes more than its bound as a tar stream */
        private ArchiveTree.@NonNull Entry counted(ArchiveTree.@NonNull Entry entry, @NonNull String source)
                throws IOException {
            this.total += Tar.entryBytes(entry.size());
            if (this.total > this.maxBytes) {
                throw new Http11.BodyCapExceededException("The tree below " + this.root + " takes more than "
                    + this.maxBytes + " bytes as an archive");
            }
            this.current = source;
            return entry;
        }

        @Override
        public @NonNull InputStream body() {
            String source = this.current;
            if (source == null) {
                throw new IllegalStateException("No entry was read yet");
            }
            try {
                this.closeOpen();
                this.open = this.sftp.openRead(source);
                return this.open;
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        /** Closes the open body and every open directory; the first failure is thrown, the others suppressed. */
        @Override
        public void close() throws IOException {
            IOException first = null;
            try {
                this.closeOpen();
            } catch (IOException failed) {
                first = failed;
            }
            for (Level level : this.levels) {
                try {
                    level.listing.close();
                } catch (IOException failed) {
                    if (first == null) {
                        first = failed;
                    } else {
                        first.addSuppressed(failed);
                    }
                }
            }
            this.levels.clear();
            if (first != null) {
                throw first;
            }
        }

        private void closeOpen() throws IOException {
            InputStream body = this.open;
            this.open = null;
            if (body != null) {
                body.close();
            }
        }
    }

    // -- writes -----------------------------------------------------------------

    void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content, @NonNull String mode,
                   @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "write a file into");
        this.session(handle, sftp -> sftp.write(path, new ByteArrayInputStream(content),
            ownedAs(sftp, PosixPaths.parentOf(path), parseMode(mode))));
    }

    void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source, @NonNull String mode,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "write a file into");
        this.session(handle, sftp -> {
            try (InputStream in = Files.newInputStream(source)) {
                return sftp.write(path, in, ownedAs(sftp, PosixPaths.parentOf(path), parseMode(mode)));
            }
        });
    }

    /**
     * AIDEV-NOTE: the part is moved over the target by one rename that replaces ({@link IncusSftp#posixRename}),
     * never a removal first, so no moment holds neither file; its length is read back before. The guest's free room
     * is read first ({@link IncusSftp#freeBytes}, statvfs@openssh.com) and a write it cannot hold is refused before
     * its first byte, as the Docker lane refuses. That room is the guest's view: on a btrfs pool the POOL's free
     * room, not a root disk size's quota, so it only catches a full pool; a quota is met by the write failing. A room
     * that cannot be read (an older Incus without the extension, a refused call, a filesystem reporting no size) is
     * unknown, neither enough nor none: the write goes on and the part beside the target keeps a full disk harmless,
     * the old file whole.
     */
    void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                           @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "write a file into");
        String directory = PosixPaths.parentOf(path);
        String part = (directory.endsWith("/") ? directory : directory + "/") + "." + PosixPaths.nameOf(path) + "."
            + Uuids.v7() + ".part";
        this.session(handle, sftp -> {
            InstanceFileSupport.requireRoom(path, roomAt(sftp, directory), size);
            try {
                sftp.write(part, body, ownedAs(sftp, directory, parseMode(mode)));
                long landed = sftp.lstat(part).size();
                if (landed != size) {
                    throw new InstanceFileSupport.CutShort(path, landed, size);
                }
                if (exists(sftp, path)) {
                    requireNoLink(sftp, path);
                }
                sftp.posixRename(part, path);
            } catch (IOException | RuntimeException failed) {
                try {
                    if (exists(sftp, part)) {
                        sftp.remove(part);
                    }
                } catch (IOException | RuntimeException left) {
                    failed.addSuppressed(left);
                }
                throw failed;
            }
            return null;
        });
    }

    /** @return the bytes free where {@code directory} is, as the guest's sftp reads them; null when unread */
    private static @Nullable Long roomAt(@NonNull IncusSftp sftp, @NonNull String directory) {
        try {
            return sftp.freeBytes(directory);
        } catch (IOException unread) {
            return null;
        }
    }

    void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                 @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "change a file's mode in");
        this.session(handle, sftp -> {
            requireNoLink(sftp, path);
            sftp.setAttributes(path, new IncusSftp.Change(null, null, parseMode(mode), null));
            return null;
        });
    }

    void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                     @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "change a file's time in");
        this.session(handle, sftp -> {
            requireNoLink(sftp, path);
            sftp.setAttributes(path, new IncusSftp.Change(null, null, null, epochSeconds));
            return null;
        });
    }

    void makeDirectory(@NonNull String handle, @NonNull String path, @NonNull Map<String, String> ownerLabels)
            throws IOException {
        this.requireOurs(handle, ownerLabels, "create a directory in");
        this.session(handle, sftp -> {
            sftp.makeDirectory(path, ownedAs(sftp, PosixPaths.parentOf(path), DIRECTORY_MODE));
            return null;
        });
    }

    /**
     * Writes every staged file in one session, each missing folder on its way made first, owned as the folder it goes
     * into, as the Docker lane stages them; a file for the workload is the workload's user's.
     *
     * AIDEV-NOTE: a file for the workload (StagedFile.forWorkload, a delivered secret) is owned by the uid the guest's
     * workload runs as, read from the instance's own definition (IncusDefinitions.runUidOf): a workspace's run user,
     * which its init drops to, else root, which a system container's init runs as. Owned as its folder it was root's
     * 0400 under /run, which a workspace's own user could not read (found 2026-12-07); the uid is the guest
     * namespace's, the one the daemon's sftp writes in.
     */
    void stage(@NonNull String handle, @NonNull List<FileStagingSupport.StagedFile> staged,
               @NonNull Map<String, String> ownerLabels) throws IOException {
        Map<String, Object> instance = this.incus.instance(handle);
        OwnerLabels.requireOwned(IncusDefinitions.ownerOf(instance), ownerLabels, handle, "stage config files into");
        int runUid = IncusDefinitions.runUidOf(instance);
        this.session(handle, sftp -> {
            for (FileStagingSupport.StagedFile file : staged) {
                String parent = PosixPaths.parentOf(file.containerPath());
                makeFolders(sftp, parent);
                int mode = parseMode(file.mode());
                sftp.write(file.containerPath(), new ByteArrayInputStream(
                    file.content().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    file.forWorkload() ? IncusSftp.Change.owned(runUid, runUid, mode) : ownedAs(sftp, parent, mode));
            }
            return null;
        });
    }

    /** Makes {@code folder} and every missing folder above it, outermost first. */
    private static void makeFolders(@NonNull IncusSftp sftp, @NonNull String folder) throws IOException {
        if (folder.isEmpty() || "/".equals(folder) || exists(sftp, folder)) {
            return;
        }
        String parent = PosixPaths.parentOf(folder);
        makeFolders(sftp, parent);
        sftp.makeDirectory(folder, ownedAs(sftp, parent, DIRECTORY_MODE));
    }

    void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "rename a file in");
        this.session(handle, sftp -> {
            if (exists(sftp, to)) {
                throw new IOException("Refusing to rename onto '" + to + "' in '" + handle + "': it exists");
            }
            sftp.rename(from, to);
            return null;
        });
    }

    /**
     * AIDEV-NOTE: a recursive delete is the daemon's own forced DELETE of the files API, one request however large
     * the tree, rather than a walk of single removes over sftp.
     */
    void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                @NonNull Map<String, String> ownerLabels) throws IOException {
        this.requireOurs(handle, ownerLabels, "delete a file in");
        if (recursive) {
            GuestUnreachable.asking(handle, () -> {
                this.incus.deleteFileTree(handle, path);
                return null;
            });
            return;
        }
        this.session(handle, sftp -> {
            if (sftp.lstat(path).kind() == FilesystemNodeKind.DIRECTORY) {
                sftp.removeDirectory(path);
            } else {
                sftp.remove(path);
            }
            return null;
        });
    }

    void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress) throws IOException {
        this.requireOurs(handle, ownerLabels, "unpack an archive into");
        this.session(handle, sftp -> {
            IncusSftp.Attributes folder = sftp.lstat(directory);
            String base = "/".equals(directory) ? "" : directory;
            long written = 0;
            ArchiveTree.Entry entry;
            while ((entry = tree.next()) != null) {
                String path = base + "/" + entry.path();
                switch (entry.kind()) {
                    case DIRECTORY -> sftp.makeDirectory(path, ownedLike(folder, entry.mode() & 0777));
                    case FILE -> sftp.write(path, tree.body(), ownedLike(folder, entry.mode() & 0777));
                    case SYMLINK -> sftp.symlink(entry.linkTarget(), path);
                    case HARDLINK, OTHER -> throw new IOException("Refusing archive entry '" + entry.path()
                        + "': the service passes files, folders and links only");
                }
                written += entry.size();
                progress.accept(written);
            }
            return null;
        });
    }

    // -- helpers ----------------------------------------------------------------

    /** A same-named FOREIGN instance is a name collision, never a write target. */
    private void requireOurs(@NonNull String handle, @NonNull Map<String, String> ownerLabels, @NonNull String what)
            throws IOException {
        OwnerLabels.requireOwned(IncusDefinitions.ownerOf(this.incus.instance(handle)), ownerLabels, handle, what);
    }

    /** @return {@code permissions} owned as the folder {@code parent} is owned */
    private static IncusSftp.@NonNull Change ownedAs(@NonNull IncusSftp sftp, @NonNull String parent,
                                                     int permissions) throws IOException {
        return ownedLike(sftp.lstat(parent), permissions);
    }

    private static IncusSftp.@NonNull Change ownedLike(IncusSftp.@NonNull Attributes folder, int permissions) {
        return new IncusSftp.Change(folder.uid(), folder.gid(), permissions, null);
    }

    private static void requireNoLink(@NonNull IncusSftp sftp, @NonNull String path) throws IOException {
        if (sftp.lstat(path).kind() == FilesystemNodeKind.SYMLINK) {
            throw new IOException("Refusing to change '" + path + "' through a symbolic link");
        }
    }

    private static boolean exists(@NonNull IncusSftp sftp, @NonNull String path) throws IOException {
        try {
            sftp.lstat(path);
            return true;
        } catch (FileNotFoundException absent) {
            return false;
        }
    }

    private static InstanceFileSupport.@NonNull Entry entryOf(@NonNull String name,
                                                              IncusSftp.@NonNull Attributes attributes) {
        FileOwner owner = attributes.uid() == null || attributes.gid() == null ? null
            : new FileOwner(attributes.uid(), attributes.gid());
        return new InstanceFileSupport.Entry(name, attributes.kind(), attributes.size(), attributes.modified(),
            PermissionBits.octal(attributes.mode()), owner);
    }

    private static @NonNull String child(@NonNull String folder, @NonNull String name) {
        return folder.endsWith("/") ? folder + name : folder + "/" + name;
    }

    private static int parseMode(@NonNull String mode) {
        return Integer.parseInt(mode, 8) & 0777;
    }

    /** @return {@code in} refused once it carries more than {@code maxBytes} */
    private static @NonNull InputStream capped(@NonNull InputStream in, long maxBytes) {
        return new UnpackBudget(maxBytes, cap -> {
            throw new IOException("The file is larger than " + cap + " bytes");
        }).count(in);
    }
}
