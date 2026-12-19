package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * The file-manager half of the driver seam (the {@link FileStagingSupport} /
 * VolumeSnapshotSupport shape): a runtime that can browse and mutate the files inside a
 * workload implements this beside {@link InstanceRuntime}. A driver that cannot simply
 * does not implement it, and the service refuses with a named violation -- never a
 * silently empty listing.
 *
 * Every path reaching an implementation has ALREADY been through
 * {@code InstanceFilePath} (lexically canonical, inside a declared volume root) and the
 * service's per-component symlink walk. An implementation therefore never re-derives
 * containment, and must never "helpfully" resolve, normalize or follow anything.
 *
 * AIDEV-NOTE: {@link #stat} is LSTAT, always. A stat that follows symlinks would make
 * the service's containment walk a check that cannot fail: it exists precisely to see
 * the link before the daemon resolves through it.
 */
public interface InstanceFileSupport {

    /**
     * One entry as the driver observed it.
     *
     * AIDEV-NOTE: a directory's size is always 0, as the API wire capture states it. Its lstat size is the host
     * filesystem's own bookkeeping (4096 on ext4, a name-length sum on btrfs), so the same volume would list
     * differently per host; the API, the Files tab and SFTP all read entries from here, so no driver can leak it.
     *
     * @param name      the basename only (never a path)
     * @param kind      lstat kind; SYMLINK is never followed by this seam
     * @param size      bytes for a file, the link text length for a symlink, 0 for a directory
     * @param modified  epoch seconds, or 0 when the driver could not tell
     * @param mode      permission bits as a 4-digit octal string, e.g. {@code 0644}
     * @param owner     its numeric owner in the workload's own ids, null when the driver could not tell
     */
    record Entry(@NonNull String name, @NonNull FilesystemNodeKind kind, long size, long modified,
                 @NonNull String mode, @Nullable FileOwner owner) {

        public Entry {
            if (kind == FilesystemNodeKind.DIRECTORY) {
                size = 0;
            }
        }

        /** An entry whose owner the driver cannot tell (a stored tree has none). */
        public Entry(@NonNull String name, @NonNull FilesystemNodeKind kind, long size, long modified,
                     @NonNull String mode) {
            this(name, kind, size, modified, mode, null);
        }
    }

    /**
     * The handle every verb below reaches the workload's files through: the workload's own while its verbs work
     * there, else one the driver opens beside it on the same volumes, so a stopped or never-started workload's files
     * are reached as the workload would reach them.
     *
     * @throws IOException when the driver cannot open one
     */
    default @NonNull String browsableHandle(@NonNull InstanceSpec spec) throws IOException {
        return spec.handle();
    }

    /**
     * Whether the workload's files are browsed as ONE tree from {@code /} (a whole system: an Incus guest) rather than
     * as the volumes and binds its spec declares (an app container, whose image layers are not its data).
     */
    default boolean browsesWholeTree() {
        return false;
    }

    /**
     * The IMMEDIATE children of a directory, never recursive.
     *
     * @param maxEntries hard cap; an implementation that would exceed it THROWS rather
     *                   than returning a truncated listing that reads like a complete one
     * @throws IOException when the workload cannot be browsed (absent, not running, or
     *                     lacking the tooling the driver needs)
     */
    @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path,
                                       int maxEntries) throws IOException;

    /**
     * lstat one path.
     *
     * @throws java.io.FileNotFoundException when nothing is there
     */
    @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException;

    /**
     * Read a whole file.
     *
     * @param maxBytes cap enforced DURING the transfer; over-size THROWS and returns
     *                 nothing, so a truncated read can never be mistaken for the file
     */
    byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes)
        throws IOException;

    /**
     * {@link #readFile} streamed to a host file, never through the heap.
     *
     * @param maxBytes cap enforced DURING the transfer; over-size THROWS and leaves no
     *                 partial {@code out}
     * @return the bytes written to {@code out}
     */
    long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
        throws IOException;

    /**
     * {@link #readFile} handed to {@code reading} as it streams from where the file lies: no host spool and no heap
     * copy, so a file of any size the tree holds is read without a second full copy of it anywhere.
     *
     * @param maxBytes cap enforced DURING the transfer; over-size THROWS
     * @return what {@code reading} returned
     */
    <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                          @NonNull StreamRead<T> reading) throws IOException;

    /**
     * {@link #readFileThrough} for a read the same tree's writes run beside (an unpack writing what it reads): a
     * driver whose streamed read holds what its writes wait for reads another way.
     *
     * @param maxBytes cap enforced DURING the transfer; over-size THROWS
     * @return what {@code reading} returned
     */
    default <T> T readFileWhileWriting(@NonNull String handle, @NonNull String path, long maxBytes,
                                       @NonNull StreamRead<T> reading) throws IOException {
        return this.readFileThrough(handle, path, maxBytes, reading);
    }

    /**
     * Create or replace one file. The workload must carry {@code ownerLabels} -- a
     * same-named FOREIGN container is a loud refusal, never a write.
     */
    void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                   @NonNull String mode, @NonNull Map<String, String> ownerLabels)
        throws IOException;

    /**
     * {@link #writeFile} from a host file, streamed: the content never sits in the heap.
     *
     * AIDEV-NOTE: {@code source}'s own permission bits are set to {@code mode}, because
     * the archive entry carries the file's mode; a caller passes a file it owns.
     */
    void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                       @NonNull String mode, @NonNull Map<String, String> ownerLabels)
        throws IOException;

    /**
     * {@link #writeFile} from a stream of exactly {@code size} bytes, landing whole or not at all: the bytes go to a
     * file beside the target, which is moved into place (a rename that replaces) only once its own length reads
     * {@code size}, so a write cut off midway leaves the file that was there as it was. The content never sits in the
     * heap, nor in a host spool file. Where the lane can read the room left where the file goes, a write that does not
     * fit is refused before its first byte; where it cannot, the part file is what keeps a full disk harmless.
     *
     * @throws CutShort when the part's length is not {@code size}; the part is removed
     * @throws NoRoom   when the room read where the file goes is less than {@code size}; nothing was written
     * @throws IOException when the write fails otherwise; the part is removed
     */
    void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                           @NonNull String mode, @NonNull Map<String, String> ownerLabels)
        throws IOException;

    /** A streamed write whose part did not hold the bytes sent: nothing was moved into place. */
    final class CutShort extends IOException {

        private final long landed;
        private final long size;

        public CutShort(@NonNull String path, long landed, long size) {
            super("The upload for '" + path + "' ended after " + landed + " of " + size + " bytes");
            this.landed = landed;
            this.size = size;
        }

        /** @return the bytes the part held */
        public long landed() {
            return this.landed;
        }

        public long size() {
            return this.size;
        }
    }

    /** A streamed write refused before its first byte: the room read where the file goes is less than it needs. */
    final class NoRoom extends IOException {

        private final long free;
        private final long size;

        public NoRoom(@NonNull String path, long free, long size) {
            super("Only " + free + " bytes are free where '" + path + "' goes, " + size + " needed");
            this.free = free;
            this.size = size;
        }

        public long free() {
            return this.free;
        }

        public long size() {
            return this.size;
        }
    }

    /**
     * Refuses a streamed write the room read where it goes cannot hold. An unknown room (null) is neither enough nor
     * none: the write goes on, the part beside the target keeping a full disk harmless.
     *
     * @throws NoRoom when {@code free} is less than {@code size}
     */
    static void requireRoom(@NonNull String path, @Nullable Long free, long size) throws NoRoom {
        if (free != null && free < size) {
            throw new NoRoom(path, free, size);
        }
    }

    /**
     * Set one entry's permission bits; never through a symlink. The workload must carry
     * {@code ownerLabels}, exactly as for {@link #writeFile}.
     *
     * @param mode permission bits only (no setuid, setgid or sticky), as {@code 0644}
     */
    void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                 @NonNull Map<String, String> ownerLabels) throws IOException;

    /**
     * Set one entry's modification time; never through a symlink. The workload must
     * carry {@code ownerLabels}, exactly as for {@link #writeFile}.
     */
    void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                     @NonNull Map<String, String> ownerLabels) throws IOException;

    /** Create one directory; an existing path is a refusal, never a silent success. */
    void makeDirectory(@NonNull String handle, @NonNull String path,
                       @NonNull Map<String, String> ownerLabels) throws IOException;

    /**
     * Rename within the same volume; an existing destination is a refusal. The workload
     * must carry {@code ownerLabels}, exactly as for {@link #writeFile}.
     */
    void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                @NonNull Map<String, String> ownerLabels) throws IOException;

    /**
     * Delete a file, a symlink, or a directory recursively. The workload must carry
     * {@code ownerLabels}, exactly as for {@link #writeFile}.
     */
    void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                @NonNull Map<String, String> ownerLabels) throws IOException;

    /**
     * Whether this tree keeps symbolic links; one that keeps none has an archive's links left out when it unpacks.
     */
    default boolean keepsLinks() {
        return true;
    }

    /** Whether this tree holds a file or folder of this name (one part of a path); an archive naming one is refused. */
    default boolean takesName(@NonNull String name) {
        return true;
    }

    /**
     * The bytes of the files below a directory, for a tree that knows them without reading (a backup's list, ruling
     * B6); null when it does not, as a live tree's is measured in its own dialog.
     */
    default @Nullable Long contentBytes(@NonNull String handle, @NonNull String directory) {
        return null;
    }

    /**
     * {@link #readFileThrough} into {@code out}: what a download streams, the one way every tree's file leaves.
     *
     * @param maxBytes cap enforced DURING the transfer; over-size THROWS
     * @return the bytes written
     */
    default long readFileInto(@NonNull String handle, @NonNull String path, long maxBytes, @NonNull OutputStream out)
        throws IOException {
        return this.readFileThrough(handle, path, maxBytes, in -> in.transferTo(out));
    }

    /** Whether {@link #writeTar} streams a directory of this tree as one archive. */
    default boolean downloadsDirectories() {
        return false;
    }

    /**
     * Streams a directory as a plain tar into {@code out}, its entries named from the directory's own name down; a
     * failure part way throws, so the archive lacks its end and is never taken for whole.
     *
     * @throws IOException when it fails, or the tree streams no directory ({@link #downloadsDirectories})
     */
    default void writeTar(@NonNull String handle, @NonNull String directory, @NonNull OutputStream out)
        throws IOException {
        throw new IOException("This tree streams no directory as an archive");
    }

    /**
     * Writes every entry of {@code tree} below {@code directory}, each landing owned as {@code directory}'s owner, as a
     * written file does. The workload must carry {@code ownerLabels}, exactly as for {@link #writeFile}.
     *
     * AIDEV-NOTE: the service judged every entry already (its path inside the directory, its link, its kind, its
     * mode, the bytes it holds, the existing directories it passes); an implementation writes them as given and never
     * re-derives containment. A directory entry is given only for a directory the tree creates, so an existing one
     * keeps its owner and mode.
     *
     * @param progress told the bytes written so far, after each entry
     * @throws IOException when a write fails; what was written before it stays
     */
    void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress)
        throws IOException;

    /** Reads a tree as it streams; it must not keep the tree past its return. */
    @FunctionalInterface
    interface TreeRead<T> {
        T read(ArchiveTree.@NonNull Reader tree) throws IOException;
    }

    /**
     * The tree below {@code directory} handed to {@code reading} as it streams, its entries named from the directory's
     * own name down ({@code world/level.dat}), never through a link: no host spool of it.
     *
     * @param maxBytes the most the tree may hold; more THROWS
     * @return what {@code reading} returned
     */
    <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes, @NonNull TreeRead<T> reading)
        throws IOException;
}
