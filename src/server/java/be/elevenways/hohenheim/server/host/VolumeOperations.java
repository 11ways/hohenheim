package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What a storage area's kind can DO to one folder -- the operations {@link VolumeBackend} declares the facts of.
 *
 * AIDEV-NOTE: the facts live on the kind (common, TeaVM-safe); the operations live here because every one of them is a
 * command on a host, which common source may not contain. {@link #forBackend} asks the kind for its operations
 * ({@link VolumeBackendKind#operations}); a registry member that is no filesystem kind (NONE, UNCHECKED) gets the
 * refusing ones, so an unknown kind can never silently fall through to "works like btrfs".
 *
 * AIDEV-NOTE: which members carry operations is DECLARED on the kind ({@link VolumeBackend#isImplemented}), and that
 * declaration is what the picker and placement narrow on; {@code VolumeOperationsTest} drives every registered member
 * through this factory and fails the build when a flag and a behaviour disagree.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public interface VolumeOperations {

    /** Where the held copies of {@code <root>/<id>/<name>} land: {@code <root>/.snapshots/...}. */
    String SNAPSHOT_DIRECTORY = ".snapshots";

    /**
     * The instant a stamped copy's name holds after its label: {@link Instant#toString} with its colons and its dot
     * made dashes, the fraction absent at a whole second (ReleaseCopies reads it back).
     */
    static @NonNull String stamp(@NonNull Instant at) {
        return at.toString().replace(':', '-').replace('.', '-');
    }

    /**
     * Create the volume directory, idempotently.
     *
     * @return whether this call made it: false when it was there already
     */
    boolean create(@NonNull String hostPath);

    /**
     * Enforce a size cap on a volume.
     *
     * @param bytes the cap, or null/0 to clear it
     */
    void setQuota(@NonNull String hostPath, @Nullable Long bytes);

    /**
     * Make a volume's files be overwritten in place (no copy-on-write) from its first file on; a volume already marked
     * is left as it is.
     *
     * AIDEV-NOTE: never on a folder that holds files without the mark: the filesystem applies it to files made after
     * it, so such a folder would hold both kinds and say neither. The caller makes the folder just before, or asks
     * again at a later materialise (a crash between making and marking it), where an empty folder is marked then.
     *
     * @throws Violations {@code volume_in_place_failed} naming why: a backend that copies every write (callers refuse
     *                    that first, InstanceVolumes' {@code volume_in_place_unsupported}), a folder that holds files
     *                    without the mark or a host that refused
     */
    void overwriteInPlace(@NonNull String hostPath);

    /** @return bytes referenced by the volume, or -1 when the backend could not answer */
    long usage(@NonNull String hostPath);

    /**
     * The volume's use, its backend's accounting switched on first where it is off.
     *
     * @param heldLimit the size limit the volume holds now, null for none: switching accounting on keeps it
     * @return bytes referenced by the volume, or -1 while the backend cannot count it yet
     */
    default long measure(@NonNull String hostPath, @Nullable Long heldLimit) {
        return usage(hostPath);
    }

    /**
     * Take a point-in-time read-only copy beside the volume.
     *
     * @return the snapshot's host path
     */
    @NonNull String snapshot(@NonNull String hostPath, @NonNull String label);

    void deleteSnapshot(@NonNull String snapshotPath);

    /**
     * A {@link #snapshot} at the place its label alone fixes ({@link #holdPath}), so the journal of the operation that
     * took it finds it again after a restart; one already there under that label is refused as a snapshot is.
     *
     * @return the copy's host path
     */
    @NonNull String hold(@NonNull String hostPath, @NonNull String label);

    /** @return where {@link #hold} puts the copy {@code label} of a folder; asks the host nothing */
    @NonNull String holdPath(@NonNull String hostPath, @NonNull String label);

    /**
     * One entry found where this kind puts the copies of a folder ({@link #snapshot}).
     *
     * @param path   its host path, the one {@link #deleteSnapshot} takes
     * @param suffix what its name holds after the folder's own: the label and the instant a stamped copy was taken at
     * @param made   whether it is the kind of entry this kind's snapshot makes (a btrfs subvolume, a directory)
     */
    record FoundCopy(@NonNull String path, @NonNull String suffix, boolean made) {
    }

    /**
     * The entries lying where this kind puts the copies of a folder, read as this controller without the helper and
     * without changing anything.
     *
     * AIDEV-NOTE: what a sweep of copies made before a record of them existed judges by name AND place; a place that
     * could not be read (one this controller may not look into, a server that did not answer) throws, its reason said,
     * and such a sweep must treat it as nothing to delete, never as no copies. A place established absent (the copy
     * tree of an area that never held one) is none.
     *
     * @return the entries, none when the place is there and empty, established absent, or of a kind that makes none
     * @throws Violations {@code volume_copies_unread} naming the place and why it could not be read
     */
    @NonNull List<FoundCopy> copies(@NonNull String hostPath);

    /**
     * What one copy in the snapshot tree holds, as the filesystem counts it.
     *
     * @param referenced every byte the copy references
     * @param exclusive  the bytes no other subvolume shares: about what deleting the copy frees
     */
    record CopyRoom(long referenced, long exclusive) {
    }

    /**
     * Counts one copy {@link #snapshot} made, read only and without walking a file: btrfs answers from the copy's quota
     * group through the helper (since {@link PrivilegedHelper.Verb#VOLUME_COPY_USAGE}).
     *
     * @return null where this kind keeps no such count, its accounting is off or still counting, or the host did not
     *         answer (an older helper among them)
     */
    default @Nullable CopyRoom copyRoom(@NonNull String copyPath) {
        return null;
    }

    /**
     * Measures copies of one folder together: what each holds that none of the later ones does, so what the first of
     * them hold together is the sum of theirs, which {@link #copyRoom} cannot say of bytes two of them share.
     *
     * AIDEV-NOTE: read only and without reading a file: btrfs compares the trees of two copies, skipping what they
     * share, and names the parts of files that differ (since {@link PrivilegedHelper.Verb#VOLUME_COPIES_APART};
     * measured 2027-01-02 on Daystrom: 33000 parts in a third of a second). Bytes of files, so an area that compresses
     * holds them in less. A volume that took files over without a second copy of them (a split's) may still share
     * them: no such volume is among what is compared, so the caller leaves those copies out.
     *
     * @param copyPaths the copies, oldest first, two at least
     * @return the bytes of each but the last, in their order; null where this kind or its server cannot say
     */
    default @Nullable List<Long> copiesApart(@NonNull List<String> copyPaths) {
        return null;
    }

    /**
     * Makes the volume again as one of its {@link #snapshot}s holds it: a writable copy of the snapshot where the volume
     * stood, whatever the volume held gone. The snapshot stays; the caller applies the volume's quota again.
     *
     * AIDEV-NOTE: the one instrument that puts a folder back without a copy on another disk: an app snapshot restored
     * in place, and the rollback point an in-place restore keeps until the app is proven up again. Refused before
     * anything goes when the snapshot is not there. On ZFS the snapshot lives inside its dataset, so a destroy of the
     * volume takes it along: only a volume never destroyed since its snapshot can be put back.
     *
     * @throws Violations {@code volume_revert_failed} naming why
     */
    void revert(@NonNull String hostPath, @NonNull String snapshotPath);

    /** Remove the volume and everything in it. */
    void destroy(@NonNull String hostPath);

    /**
     * Counts the filesystem of an area's {@code root} again, in the background, where it says its count is not kept,
     * so no size limit there holds until it is counted; nothing for a kind that keeps no count of its own to lose.
     */
    default void countAgain(@NonNull String root) {
    }

    /**
     * Whether the volume is there, asked without privilege.
     *
     * @return true when it is there, false only when the nearest folder above it that is there could be looked into and
     *         it is not, null when that cannot be told (a folder above it this controller may not look into)
     */
    @Nullable Boolean present(@NonNull String hostPath);

    /**
     * Remove an owner's folder ({@code <root>/<instance>}) and its snapshot mirror when nothing is left in them; a
     * folder that still holds anything, or is absent, stays as it is.
     */
    void pruneOwner(@NonNull String ownerPath);

    /**
     * Give the volume directory itself to a uid, so the workload can write in its own home.
     *
     * AIDEV-NOTE: the DIRECTORY only, never a recursive chown. A workspace's home holds a
     * checkout and a node_modules tree; walking it on every deploy is minutes of host I/O,
     * and a recursive chown would also rewrite ownership a build deliberately set. The
     * files inside are already the workload's own, because the workload is the only thing
     * that ever writes them.
     */
    void own(@NonNull String hostPath, int uid);

    /**
     * Give the volume directory itself to the owner its declaration names (an app image's own user and group), mode
     * 0770; never what it holds.
     *
     * AIDEV-NOTE: below the uid floor {@link #own} keeps, as such images run: the folder is bound into a container
     * whose root could give it to anyone anyway. An unprivileged controller asks the helper (since
     * {@link PrivilegedHelper#DECLARED_OWNER_SINCE}), which refuses root and every number the machine's own accounts
     * and groups hold, so a compromised service user cannot hand a folder to one of them; a controller running as root
     * is root already and gives it with its own commands, as {@link #own} does there.
     */
    void ownAs(@NonNull String hostPath, int uid, int gid);

    /**
     * Give a folder just put back from the archive of an app that ran as its own user to the app it was put back
     * into: what that user owned in it, its group and the ACL entries naming it alike, becomes {@code uid}'s; root's,
     * a shared folder's group and every other owner stay as archived.
     *
     * AIDEV-NOTE: the number to replace is read off the folder itself, as the archive laid it: such an app's folder is
     * given to its user at every deploy ({@link #own}), so its top names that user in every archive, an older one and
     * one made on another server among them, and no manifest has to. Asked before anything runs on the folder and
     * before {@link #own} gives its top to {@code uid}.
     */
    void renumber(@NonNull String hostPath, int uid);

    /**
     * Give a shared folder its group: the group and the setgid bit on the folder itself, and a default ACL giving the
     * group read and write, so what one writer makes inside it the next may change.
     */
    void share(@NonNull String hostPath, int group);

    /**
     * Claim a shared folder's group number from its machine; refused for a folder that is not there.
     *
     * AIDEV-NOTE: the machine's helper keeps the ledger of every shared folder's number, whichever Hohenheim
     * installation made it, so two installations sharing one machine never hand one number out twice; asked again for
     * the same folder it answers the same number. A folder on the machine's storage that the ledger does not name yet
     * (made by a helper older than 23) holds its number all the same: claimed, it is entered with the group it carries,
     * and no other claim is handed that group.
     *
     * @param own the number the folder must hold (a folder's row already names it), null for any the machine hands out
     * @return the number the folder holds on its machine
     */
    int claimGroup(@NonNull String hostPath, @Nullable Integer own);

    /**
     * Let unprivileged system containers of the folder's machine map its group straight through their id map, asked
     * only before such a container that writes in it is made; refused for a folder the ledger does not name.
     */
    void mapGroup(@NonNull String hostPath);

    /**
     * Let unprivileged system containers map an inner group of a folder on a pool of drives as they are: one a folder
     * directly inside it carries, which no other folder holds; refused for any other number.
     */
    void mapInnerGroup(@NonNull String hostPath, int group);

    /**
     * Give a shared folder's group number back to its machine once the folder is gone, and its mapping for guests with
     * it; refused while the folder is there.
     */
    void releaseGroup(@NonNull String hostPath);

    /** @return the machine's ledger lines of folders on this helper's own storage: host path to group number */
    @NonNull Map<String, Integer> sharedGroups();

    /**
     * The files of the shared folders of this area as the file manager's tree, each reached by its place on the server
     * as the handle: read and written as the folder's group alone ({@link PrivilegedHelper.Verb#VOLUME_FILES}).
     */
    @NonNull InstanceFileSupport folderFiles();

    /**
     * Whether a group an entry's ACL names reaches a program through the area's own mount, as the folder's own group
     * does: true for a filesystem the kernel checks itself.
     *
     * @param root the area's root
     * @return null where that could not be read
     */
    default @Nullable Boolean takesGroupsByName(@NonNull String root) {
        return true;
    }

    /**
     * Walks a shared folder for Repair access, one call of at most {@code mostEntries} entries and {@code mostSeconds}
     * seconds: with {@code repair} every entry set as {@link #share} gives a new folder, without it only counted.
     *
     * @param close  whether others lose write too, once the entry's group and the group's rights are right (from helper
     *               {@link PrivilegedHelper#CLOSE_OTHERS_SINCE}); without it others' write is left and counted
     * @param top    the one top folder walked, by name; null for the whole folder
     * @param cursor where an earlier call stopped ({@link AccessWalk#next}); null to begin
     * @param since  only an entry changed from then on is judged (a folder keeping its own access, from helper
     *               {@link PrivilegedHelper#KEEP_ACCESS_SINCE}); null for every entry
     * @param users  the users every entry names beside the folder's groups, and those whose name is taken off (from
     *               helper {@link PrivilegedHelper#NAMES_USERS_SINCE}, asked only when there is one)
     * @return what the call walked, its refusal included, never thrown
     */
    @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close, @Nullable String top,
                                   @Nullable String cursor, int mostEntries, int mostSeconds, @Nullable Instant since,
                                   AccessWalk.@NonNull Users users);

    /** {@link #walkAccess} of a folder whose entries name its groups alone. */
    default @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close,
                                           @Nullable String top, @Nullable String cursor, int mostEntries,
                                           int mostSeconds, @Nullable Instant since) {
        return this.walkAccess(hostPath, repair, close, top, cursor, mostEntries, mostSeconds, since,
            AccessWalk.Users.NONE);
    }

    /**
     * Asks the kernel whether running programs may write in a shared folder, changing nothing.
     *
     * @param programs who they run as, read from their server's {@code /proc}; none of them root
     * @param before   a folder changed from then on is not judged; null for all
     */
    @NonNull AccessReach reachAccess(@NonNull String hostPath, @NonNull List<AccessReach.Who> programs,
                                     @Nullable Instant before);

    /**
     * Capture a snapshot's contents ({@link #snapshot}) as a tar into {@code sink}, numeric owners and POSIX ACLs kept:
     * a backup streams it straight into its archive, so no tar of it lands on a disk.
     *
     * AIDEV-NOTE: never the live volume: a snapshot is the one point in time the whole volume is read at, so the
     * caller decides how its owner was held still for it (SnapshotPause) and reads it after the owner runs again.
     *
     * @param sink     the caller's, flushed and never closed
     * @param maxBytes cap on the tar, enforced while it is written
     * @return the tar's size in bytes
     */
    long archive(@NonNull String snapshotPath, @NonNull OutputStream sink, long maxBytes);

    /**
     * {@link #archive(String, OutputStream, long)} into a file at {@code target}, which a move carries.
     *
     * @return the tar's size in bytes
     */
    default long archive(@NonNull String snapshotPath, @NonNull Path target, long maxBytes) {
        try (OutputStream file = Files.newOutputStream(target)) {
            return this.archive(snapshotPath, file, maxBytes);
        } catch (IOException unwritable) {
            throw new UncheckedIOException(unwritable);
        }
    }

    /**
     * Reads back an archive {@link #archive} wrote, entry by entry and file by file: what a move compares its two
     * copies by.
     */
    default Tar.@NonNull Listing listingOf(@NonNull Path archive) throws IOException {
        return Tar.listingOf(archive);
    }

    /**
     * Unpack a tar {@link #archive} wrote into the volume, refused unless it holds nothing: every caller makes it fresh.
     *
     * @param ownerUid the uid every unpacked entry is given to, or null to keep the captured owners: a workspace's
     *                 files belong to its derived uid, which a restored record does not share with its source
     * @param confined whether the content is its tenant's own writing (a shared folder's), unpacked through the
     *                 helper alone, version {@link PrivilegedHelper#CONFINED_WRITE_SINCE} or later, with no device node
     *                 and no file keeping a set-id bit; false puts a declared volume's back as it was archived
     */
    default void restore(@NonNull String hostPath, @NonNull Path source, @Nullable Integer ownerUid,
                         boolean confined) {
        try (InputStream in = Files.newInputStream(source)) {
            restore(hostPath, in, ownerUid, confined);
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /**
     * Lists a folder as it stands now, itself first: per entry its kind, size, modified and changed time, owner with
     * mode and path, tab separated, each ended by a NUL.
     *
     * @throws Violations {@code volume_files_unread} when it could not be read whole
     */
    default void listFiles(@NonNull String hostPath, @NonNull OutputStream sink, long maxBytes) {
        this.listFiles(hostPath, null, sink, maxBytes);
    }

    /** {@link #listFiles(String, OutputStream, long)} of a folder inside it, by its path below the volume. */
    void listFiles(@NonNull String hostPath, @Nullable String below, @NonNull OutputStream sink, long maxBytes);

    /** What is done with a folder inside a volume that becomes a volume of its own. */
    enum SplitStep {
        /** From a held copy of the volume, while the app runs. */
        FILL,
        /** What is new since, while the app stands stopped. */
        TAKE,
        /** {@link #TAKE}, and what the folder no longer holds goes from the volume, which no app has used yet. */
        TAKE_FIRST,
        /**
         * What only the volume holds, back into the folder while the app stands stopped, each file whole and never over
         * one there.
         */
        BACK,
        /**
         * The folder is emptied, itself kept as the place the volume is mounted at; on two areas only once every byte
         * was compared.
         */
        CLEAR
    }

    /**
     * @return whether the storage gives a file of the folder to the empty volume {@code target} without a second copy
     *         of its data
     */
    boolean sharesInto(@NonNull String hostPath, @NonNull String below, @NonNull String target);

    /**
     * Runs one step of making the folder {@code below} a volume the volume {@code target}. On one area data is shared
     * between both or the step fails, never copied; a target on another area of the server is a copy. A step cut off
     * is repaired by asking it again.
     *
     *
     * @param copy the held copy {@link SplitStep#FILL} reads, null for the other steps
     * @throws Violations {@code volume_split_failed} in the server's own words
     */
    void split(@NonNull SplitStep step, @NonNull String hostPath, @NonNull String below, @NonNull String target,
               @Nullable String copy);

    /** Writes a tar of what changed in the folder since the second given; a file that goes meanwhile is left out. */
    void readFiles(@NonNull String hostPath, long changedSince, @NonNull OutputStream sink);

    /**
     * Unpacks a tar into a folder that may hold files and be in use, as the user owning the folder, so nothing in it
     * can lead the unpack elsewhere; refused for a folder of root's or one holding a link.
     */
    void addFiles(@NonNull String hostPath, @NonNull InputStream tar);

    /**
     * {@link #restore(String, Path, Integer, boolean)} of a tar read as it streams; the caller closes it.
     *
     * AIDEV-NOTE: the unpack may act on bytes before the stream's end proves them (a backup's first GCM message is
     * released before its tag): only into a fresh folder nothing mounts, runs or serves until its caller judged the
     * whole stream (InstanceBackups' pinned copy, BackupArchive.Cursor#judge).
     */
    void restore(@NonNull String hostPath, @NonNull InputStream source, @Nullable Integer ownerUid, boolean confined);

    /**
     * Measures the filesystem holding a path.
     *
     * AIDEV-NOTE: every member answers, the unimplemented ones too: measuring reads the filesystem and creates no
     * volume, so it is no capability a backend could lack ({@link #spaceOver}).
     *
     * @return the size and free bytes, null when the host could not answer
     */
    @Nullable DiskSpace space(@NonNull String path);

    /**
     * What the machine shows at an area's root now ({@link RootFacts}), and which of these folders are in it. Every
     * member answers, as {@link #space}.
     *
     * @return the facts, null when the machine did not answer
     */
    @Nullable RootFacts rootFacts(@NonNull String root, @NonNull Collection<String> folders);

    /**
     * Measures the filesystem holding a path's deepest existing ancestor, so a volume root that is created on first use
     * still reads.
     *
     * @return the size and free bytes, null when the host could not answer
     */
    static @Nullable DiskSpace spaceOver(@NonNull HostShell shell, @NonNull String path) {
        HostShell.Result result = shell.run("p=" + HostShell.quote(path) + "; "
            + "while [ ! -e \"$p\" ] && [ \"$p\" != \"/\" ]; do p=$(dirname \"$p\"); done; "
            + "df -B1 --output=size,avail \"$p\"");
        String[] lines = result.text().trim().split("\n");
        try {
            String[] figures = lines[lines.length - 1].trim().split("\\s+");
            if (result.ok() && figures.length == 2) {
                return new DiskSpace(Long.parseLong(figures[0]), Long.parseLong(figures[1]));
            }
        } catch (IllegalArgumentException unparseable) {
            // unanswerable, like a failed df
        }
        Blast.log("VOLUMES: could not measure the space of", path, "-", result.text());
        return null;
    }

    /** @return bytes free on the filesystem holding {@code path}, or -1 when the host could not answer */
    default long availableBytes(@NonNull String path) {
        DiskSpace space = this.space(path);
        return space == null ? -1 : space.freeBytes();
    }

    /** Who answers for one host's volume operations; a test installs a directory-backed one. */
    @FunctionalInterface
    interface Hosts {

        /** @return the operations of the host's FIRST area, its volume root */
        @NonNull VolumeOperations forHost(@NonNull Row server);

        /**
         * @param root the area's root
         * @param kind the area's kind
         * @param first whether it is the host's first area, its volume root
         * @return the operations of one area of a host
         */
        default @NonNull VolumeOperations forArea(@NonNull Row server, @NonNull String root,
                                                  @NonNull VolumeBackend kind, boolean first) {
            return first ? this.forHost(server)
                : forBackend(kind, HostShell.forHost(server), PrivilegedHelper.rootSince(root));
        }

        /** Which storage a host keeps its volumes on: two hosts answering alike name one directory tree. */
        default @NonNull String storageOf(@NonNull Row server) {
            if (!HostModel.hasSshLane(server)) {
                return "local";
            }
            String target = String.valueOf((Object) server.get(HostModel.SSH_TARGET));
            return "ssh:" + target.substring(target.indexOf('@') + 1);
        }
    }

    /** The seam behind {@link #forHost}: the host's detected kind over its shell. */
    PlatformSeam<Hosts> HOSTS = PlatformSeam.withDefault(Hosts.class,
        server -> forBackend(HostModel.volumeBackendOf(server), HostShell.forHost(server), 0));

    /** The operations of one inventoried host's first area. */
    static @NonNull VolumeOperations forHost(@NonNull Row server) {
        return HOSTS.require().forHost(server);
    }

    /** The operations of one kind over a shell, asking no helper beyond each verb's own. */
    static @NonNull VolumeOperations forBackend(@NonNull VolumeBackend backend, @NonNull HostShell shell) {
        return forBackend(backend, shell, 0);
    }

    /**
     * The operations of one kind over a shell.
     *
     * @param helperMinimum the lowest helper version every verb asks, beside its own
     * @return the kind's operations; the refusing ones for a member that is no filesystem kind
     */
    static @NonNull VolumeOperations forBackend(@NonNull VolumeBackend backend, @NonNull HostShell shell,
                                                int helperMinimum) {
        return backend instanceof VolumeBackendKind kind ? kind.operations(shell, helperMinimum)
            : new UnimplementedVolumeOperations(backend, shell);
    }

    /** The refusal every unimplemented backend answers every volume operation with; measuring still answers. */
    final class UnimplementedVolumeOperations implements VolumeOperations {

        private final VolumeBackend backend;
        private final HostShell shell;

        UnimplementedVolumeOperations(@NonNull VolumeBackend backend, @NonNull HostShell shell) {
            this.backend = backend;
            this.shell = shell;
        }

        private Violations refuse() {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_backend_unimplemented")
                .withArg("backend", this.backend.label()));
        }

        @Override public boolean create(@NonNull String hostPath) { throw refuse(); }

        @Override public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
            throw refuse();
        }

        @Override public void overwriteInPlace(@NonNull String hostPath) { throw refuse(); }

        @Override public long usage(@NonNull String hostPath) { throw refuse(); }

        @Override public @NonNull String snapshot(@NonNull String hostPath,
                                                  @NonNull String label) {
            throw refuse();
        }

        @Override public @NonNull String hold(@NonNull String hostPath, @NonNull String label) { throw refuse(); }

        @Override public @NonNull String holdPath(@NonNull String hostPath, @NonNull String label) {
            throw refuse();
        }

        @Override public void deleteSnapshot(@NonNull String snapshotPath) { throw refuse(); }

        @Override public @NonNull List<FoundCopy> copies(@NonNull String hostPath) { throw refuse(); }

        @Override public void revert(@NonNull String hostPath, @NonNull String snapshotPath) { throw refuse(); }

        @Override public void destroy(@NonNull String hostPath) { throw refuse(); }

        @Override public @Nullable Boolean present(@NonNull String hostPath) { throw refuse(); }

        @Override public void pruneOwner(@NonNull String ownerPath) { throw refuse(); }

        @Override public void own(@NonNull String hostPath, int uid) { throw refuse(); }
        @Override public void ownAs(@NonNull String hostPath, int uid, int gid) { throw refuse(); }
        @Override public void renumber(@NonNull String hostPath, int uid) { throw refuse(); }
        @Override public void share(@NonNull String hostPath, int group) { throw refuse(); }
        @Override public int claimGroup(@NonNull String hostPath, @Nullable Integer own) { throw refuse(); }
        @Override public void mapGroup(@NonNull String hostPath) { throw refuse(); }
        @Override public void mapInnerGroup(@NonNull String hostPath, int group) { throw refuse(); }
        @Override public void releaseGroup(@NonNull String hostPath) { throw refuse(); }
        @Override public @NonNull Map<String, Integer> sharedGroups() { throw refuse(); }
        @Override public @NonNull InstanceFileSupport folderFiles() { throw refuse(); }
        @Override public @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close,
                                                        @Nullable String top, @Nullable String cursor, int mostEntries,
                                                        int mostSeconds, @Nullable Instant since,
                                                        AccessWalk.@NonNull Users users) {
            throw refuse();
        }
        @Override public @NonNull AccessReach reachAccess(@NonNull String hostPath,
                                                          @NonNull List<AccessReach.Who> programs,
                                                          @Nullable Instant before) {
            throw refuse();
        }

        @Override public void listFiles(@NonNull String hostPath, @Nullable String below, @NonNull OutputStream sink,
                                        long maxBytes) {
            throw refuse();
        }

        @Override public boolean sharesInto(@NonNull String hostPath, @NonNull String below, @NonNull String target) {
            throw refuse();
        }

        @Override public void split(@NonNull SplitStep step, @NonNull String hostPath, @NonNull String below,
                                    @NonNull String target, @Nullable String copy) {
            throw refuse();
        }

        @Override public void readFiles(@NonNull String hostPath, long changedSince, @NonNull OutputStream sink) {
            throw refuse();
        }

        @Override public void addFiles(@NonNull String hostPath, @NonNull InputStream tar) { throw refuse(); }

        @Override public long archive(@NonNull String snapshotPath, @NonNull OutputStream sink, long maxBytes) {
            throw refuse();
        }

        @Override public void restore(@NonNull String hostPath, @NonNull InputStream source, @Nullable Integer ownerUid,
                                      boolean confined) {
            throw refuse();
        }

        @Override public @Nullable DiskSpace space(@NonNull String path) { return spaceOver(this.shell, path); }
        @Override public @Nullable RootFacts rootFacts(@NonNull String root, @NonNull Collection<String> folders) {
            return RootFacts.read(this.shell, root, folders);
        }
    }
}
