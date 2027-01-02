package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.AccessReach;
import be.elevenways.hohenheim.server.host.AccessWalk;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.RootFacts;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.CountingOutputStream;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.function.Consumer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * A directory-backed host volume storage per host record, installed on {@link VolumeOperations#HOSTS}: every host
 * keeps its volumes under its own directory, so a move between two host records crosses storage the way two
 * machines do. A snapshot is a real copy beside them, read by an archive and gone on its delete.
 *
 * AIDEV-NOTE: the payload format is a zip, not a tar; only this fake writes and reads it, which is all the backup
 * and migration lanes ask of a payload (opaque, checksummed bytes).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class FakeHostVolumes implements VolumeOperations.Hosts {

    /** What every fake host reports free on its volume storage. */
    public static volatile long availableBytes = Long.MAX_VALUE / 4;

    /** What one storage area reports free instead, by its root: a path under it reads its figure. */
    public static final Map<String, Long> FREE_UNDER = new ConcurrentHashMap<>();

    /** How large the file system of one storage area is, by its root; one not named is as large as what is free. */
    public static final Map<String, Long> SIZE_UNDER = new ConcurrentHashMap<>();

    /** The uid each restored volume (host path on a host) was last given, by {@code <server>:<path>}. */
    static final Map<String, Integer> RESTORED_OWNERS = new ConcurrentHashMap<>();

    /**
     * Each volume path made overwritten in place, by {@code <server>:<path>}, with how many entries its folder held
     * when it was: what the host showed before the first file.
     */
    static final Map<String, Integer> IN_PLACE = new ConcurrentHashMap<>();

    /**
     * What the hosts did to volumes, in order: {@code snapshot <path>}, {@code archive <snapshot path>},
     * {@code revert <path>}, {@code quota <path> <bytes or none>} and {@code own <path> <uid>:<gid>}.
     */
    public static final List<String> SEEN = new CopyOnWriteArrayList<>();

    /** Run as each snapshot starts to be read into its tar: what a test looks at while a backup reads a folder. */
    public static volatile @Nullable Runnable whileArchiving;

    /**
     * Each fake host's ledger of shared folders' group numbers, as its helper keeps it ({@code volume-group}), by
     * {@code <server>} then folder path: a test enters another installation's folder here to hold a number.
     */
    public static final Map<String, Map<String, Integer>> SHARED_GROUPS = new ConcurrentHashMap<>();

    /** The shared folder paths whose share the fake host refuses, as a helper whose chgrp fails does. */
    public static final Set<String> SHARE_FAILS = ConcurrentHashMap.newKeySet();

    /** The storage area roots the fake hosts show as not mounted: a release under one is refused, as the helper does. */
    public static final Set<String> UNMOUNTED = ConcurrentHashMap.newKeySet();

    /** The folders a machine cannot look into, and those it shows gone while others are there. */
    public static final Set<String> CLOSED = ConcurrentHashMap.newKeySet();
    public static final Set<String> AWAY = ConcurrentHashMap.newKeySet();

    /** The file system a storage area's root shows instead of its host's own, by its root: another disk put there. */
    public static final Map<String, String> FILE_SYSTEMS = new ConcurrentHashMap<>();

    /** The folder paths whose removal the fake host refuses, as a helper meeting a busy mount does. */
    public static final Set<String> DESTROY_FAILS = ConcurrentHashMap.newKeySet();

    /** Consumed by the next snapshot, run before it is taken: a test noting what holds then, or failing it. */
    public static final AtomicReference<Runnable> DURING_SNAPSHOT = new AtomicReference<>();

    /**
     * Whether the next restore lands its first file that holds anything altered in its first byte, its size as sent:
     * a copy only a check of what its files hold tells from the original.
     */
    public static final AtomicBoolean ALTER_NEXT_RESTORE = new AtomicBoolean();

    /** The folder paths whose next restore the fake host refuses part way, as a helper meeting a device node does. */
    public static final Set<String> RESTORE_FAILS = ConcurrentHashMap.newKeySet();

    /** The folder paths whose make the fake host refuses, as a storage that cannot make a subvolume does. */
    public static final Set<String> CREATE_FAILS = ConcurrentHashMap.newKeySet();

    /** Folders whose storage gives no file's data to another folder. */
    public static final Set<String> UNSHARED = ConcurrentHashMap.newKeySet();

    /** Run at the start of each listing of a folder in use: what its app writes meanwhile. */
    public static final AtomicReference<Runnable> DURING_LIST = new AtomicReference<>();

    /** Run at the start of each step of a split, before anything of it: a failure, a death, or what an app does then. */
    public static final AtomicReference<Consumer<VolumeOperations.SplitStep>> DURING_SPLIT = new AtomicReference<>();

    /** Run with the folder's path at the start of each revert, before anything of it changes: a failure or a death. */
    public static final AtomicReference<Consumer<String>> DURING_REVERT = new AtomicReference<>();

    /** Run with the folder's path at the start of each restore into it, before any byte lands: a test noting staging */
    public static final AtomicReference<Consumer<String>> DURING_RESTORE = new AtomicReference<>();

    /** The folder paths whose copies the fake host cannot list, as a place this controller may not look into. */
    public static final Set<String> COPIES_UNREAD = ConcurrentHashMap.newKeySet();

    /** The group each file written into a fake host's shared folder landed in, by its path in the fake tree. */
    public static final Map<String, Integer> FOLDER_FILE_GROUPS = new ConcurrentHashMap<>();

    /**
     * What each walk of a shared folder answers, in turn, as the helper's volume-repair arm prints it (what a walk
     * sets is the kernel's truth: JoinedPoolLiveTest walks real drives).
     */
    public static final Deque<HostShell.Result> WALKS = new ConcurrentLinkedDeque<>();

    /** What the kernel answers the next looks at a folder's programs; none left leaves them not known. */
    public static final Deque<AccessReach> REACHES = new ConcurrentLinkedDeque<>();

    /**
     * Whose an entry of the fake tree is, by its path there: a folder given to an app's user ({@code own}), an entry a
     * test gave to somebody ({@link #give}); one nobody gave is this test's own user's, as every file here really is.
     */
    private static final Map<Path, Owned> OWNED = new ConcurrentHashMap<>();

    /** The numbers owning an entry, and its mode. */
    public record Owned(int uid, int gid, int mode) {
    }

    /** Gives an entry of the fake tree to somebody, as the program running on it would have written it. */
    public static void give(@NonNull Path entry, int uid, int gid, int mode) {
        OWNED.put(entry, new Owned(uid, gid, mode));
    }

    /** @return whose an entry of the fake tree is, null when nobody gave it to anyone */
    public static @Nullable Owned ownedOf(@NonNull Path entry) {
        return OWNED.get(entry);
    }

    /** What a fake host's volume storage counts, as btrfs's quota accounting does or does not. */
    public enum Accounting {
        /** It counts every folder. */
        ON,
        /** It counts nothing until a size limit's verb switches it on (a fresh volume root). */
        OFF,
        /** Switched on, it never finishes counting what the folders held already (a rescan that does not end). */
        OFF_NEVER_COUNTS
    }

    /** The accounting of every fake host's volume storage; {@link #install} puts it {@link Accounting#ON}. */
    public static volatile Accounting accounting = Accounting.ON;

    private static final AtomicInteger SNAPSHOTS = new AtomicInteger();

    private final Path root;

    private FakeHostVolumes(@NonNull Path root) {
        this.root = root;
    }

    /** Install a fresh storage tree; {@link #uninstall} puts the real hosts back. */
    public static @NonNull FakeHostVolumes install() throws IOException {
        FakeHostVolumes fake = new FakeHostVolumes(Files.createTempDirectory("fake-host-volumes"));
        VolumeOperations.HOSTS.install(fake);
        availableBytes = Long.MAX_VALUE / 4;
        FREE_UNDER.clear();
        SIZE_UNDER.clear();
        RESTORED_OWNERS.clear();
        IN_PLACE.clear();
        SEEN.clear();
        SHARED_GROUPS.clear();
        SHARE_FAILS.clear();
        UNMOUNTED.clear();
        FILE_SYSTEMS.clear();
        DESTROY_FAILS.clear();
        accounting = Accounting.ON;
        realPaths = false;
        DURING_SNAPSHOT.set(null);
        ALTER_NEXT_RESTORE.set(false);
        RESTORE_FAILS.clear();
        CREATE_FAILS.clear();
        UNSHARED.clear();
        DURING_SPLIT.set(null);
        DURING_LIST.set(null);
        COPIES_UNREAD.clear();
        DURING_REVERT.set(null);
        FOLDER_FILE_GROUPS.clear();
        WALKS.clear();
        REACHES.clear();
        AccessRepairs.settlesIn = null;
        OWNED.clear();
        return fake;
    }

    public static void uninstall() {
        AccessRepairs.settlesIn = AccessRepairs.SETTLES_IN;
        VolumeOperations.HOSTS.uninstall();
    }

    /** @return the folder this fake's own storage trees lie in, which its installer removes when done */
    public @NonNull Path root() {
        return this.root;
    }

    /**
     * Whether every host keeps its folders at their own paths on this machine, so a container of this machine's
     * Docker binds them as a server's would (a Borg helper reading held copies); off, each host has a tree of its own.
     */
    public static volatile boolean realPaths;

    /** Where one host keeps one volume path; a snapshot's copy in a tree of their own, never beside its volume. */
    public @NonNull Path directoryOf(@NonNull String serverName, @NonNull String hostPath) {
        if (realPaths) {
            return Path.of(hostPath);
        }
        Path host = this.root.resolve(serverName);
        return hostPath.contains("@") ? host.resolve(".snapshots").resolve(hostPath.replace('/', '_'))
            : host.resolve(hostPath.replaceFirst("^/+", ""));
    }

    /** @return whether the host made the volume path overwritten in place while its folder held nothing */
    public static boolean madeInPlaceEmpty(@NonNull String serverName, @NonNull String hostPath) {
        return Integer.valueOf(0).equals(IN_PLACE.get(serverName + ":" + hostPath));
    }

    @Override
    public @NonNull VolumeOperations forHost(@NonNull Row server) {
        return new Host(String.valueOf((Object) server.get(HostModel.NAME)));
    }

    /** Every storage area of a fake host keeps its folders in that host's one tree, by their paths. */
    @Override
    public @NonNull VolumeOperations forArea(@NonNull Row server, @NonNull String root, @NonNull VolumeBackend kind,
                                             boolean first) {
        return forHost(server);
    }

    @Override
    public @NonNull String storageOf(@NonNull Row server) {
        return String.valueOf((Object) server.get(HostModel.NAME));
    }

    private final class Host implements VolumeOperations {

        private final String server;

        Host(@NonNull String server) {
            this.server = server;
        }

        private Path dir(String hostPath) {
            return directoryOf(this.server, hostPath);
        }

        @Override
        public boolean create(@NonNull String hostPath) {
            if (CREATE_FAILS.contains(hostPath)) {
                throw new IllegalStateException("ERROR: cannot create subvolume '" + hostPath + "': No space left");
            }
            try {
                boolean made = !Files.exists(dir(hostPath));
                Files.createDirectories(dir(hostPath));
                return made;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
            if (accounting == Accounting.OFF) {
                accounting = Accounting.ON;
            }
            SEEN.add("quota " + hostPath + " " + (bytes == null ? "none" : bytes));
        }

        /** As btrfs's verb: a marked folder is left, an empty one marked, one holding files without it refused. */
        @Override
        public void overwriteInPlace(@NonNull String hostPath) {
            String key = this.server + ":" + hostPath;
            if (IN_PLACE.containsKey(key)) {
                return;
            }
            try (Stream<Path> entries = Files.list(dir(hostPath))) {
                int held = (int) entries.count();
                if (held > 0) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_in_place_failed")
                        .withArg("path", hostPath).withArg("backend", "btrfs")
                        .withArg("reason", hostPath + " already holds files"));
                }
                IN_PLACE.put(key, held);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * As the backend's own accounting: the bytes its files hold, -1 for a folder that is not there or storage that
         * does not count ({@link #accounting}).
         */
        @Override
        public long usage(@NonNull String hostPath) {
            Path directory = dir(hostPath);
            if (!Files.isDirectory(directory) || accounting != Accounting.ON) {
                return -1;
            }
            try (Stream<Path> walk = Files.walk(directory)) {
                long bytes = 0;
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    bytes += Files.size(file);
                }
                return bytes;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** As btrfs's: an uncounted folder's storage switched on through its size limit's verb, then counted. */
        @Override
        public long measure(@NonNull String hostPath, @Nullable Long heldLimit) {
            long used = usage(hostPath);
            if (used >= 0) {
                return used;
            }
            setQuota(hostPath, heldLimit);
            return usage(hostPath);
        }

        @Override
        public @NonNull String snapshot(@NonNull String hostPath, @NonNull String label) {
            return copied(hostPath, hostPath + "@" + label + "-" + SNAPSHOTS.incrementAndGet());
        }

        @Override
        public @NonNull String hold(@NonNull String hostPath, @NonNull String label) {
            return copied(hostPath, holdPath(hostPath, label));
        }

        @Override
        public @NonNull String holdPath(@NonNull String hostPath, @NonNull String label) {
            return hostPath + "@" + label;
        }

        private @NonNull String copied(@NonNull String hostPath, @NonNull String target) {
            Runnable during = DURING_SNAPSHOT.getAndSet(null);
            if (during != null) {
                during.run();
            }
            Path from = dir(hostPath);
            Path to = dir(target);
            try (Stream<Path> walk = Files.exists(from) ? Files.walk(from) : Stream.empty()) {
                Files.createDirectories(to);
                for (Path path : walk.toList()) {
                    Path copy = to.resolve(from.relativize(path).toString());
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copy);
                    } else {
                        // With its time, as every snapshot keeps it.
                        Files.copy(path, copy, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            carryOwners(from, to);
            SEEN.add("snapshot " + hostPath);
            return target;
        }

        @Override
        public void deleteSnapshot(@NonNull String snapshotPath) {
            destroy(snapshotPath);
        }

        /**
         * As a kind's listing of where a folder's copies lie: every entry of its snapshot tree named after the folder,
         * a directory being what a snapshot makes; refused, as a shell that may not look there, for a folder in
         * {@link #COPIES_UNREAD}.
         */
        @Override
        public @NonNull List<FoundCopy> copies(@NonNull String hostPath) {
            if (COPIES_UNREAD.contains(hostPath)) {
                throw new IllegalStateException("ls: cannot open directory '" + hostPath + "': Permission denied");
            }
            Path tree = dir(hostPath + "@").getParent();
            String prefix = dir(hostPath + "@").getFileName().toString();
            List<FoundCopy> found = new ArrayList<>();
            if (!Files.isDirectory(tree)) {
                return found;
            }
            try (Stream<Path> entries = Files.list(tree)) {
                for (Path entry : entries.sorted().toList()) {
                    String name = entry.getFileName().toString();
                    if (name.startsWith(prefix)) {
                        String suffix = name.substring(prefix.length());
                        found.add(new FoundCopy(hostPath + "@" + suffix, suffix, Files.isDirectory(entry)));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return found;
        }

        /**
         * As btrfs's quota group of a copy: what it holds, and what of it neither its folder nor another copy of that
         * folder does, a file with the same name and text being one file; none while accounting is off.
         */
        @Override
        public @Nullable CopyRoom copyRoom(@NonNull String copyPath) {
            long used = usage(copyPath);
            if (used < 0) {
                return null;
            }
            String folder = copyPath.substring(0, copyPath.indexOf('@'));
            List<Path> others = new ArrayList<>(List.of(dir(folder)));
            copies(folder).stream().map(copy -> dir(copy.path())).filter(copy -> !copy.equals(dir(copyPath)))
                .forEach(others::add);
            return new CopyRoom(used, alone(dir(copyPath), others));
        }

        /** As the comparison of each copy with every later one; none while accounting is off. */
        @Override
        public @Nullable List<Long> copiesApart(@NonNull List<String> copyPaths) {
            if (accounting != Accounting.ON) {
                return null;
            }
            List<Path> copies = copyPaths.stream().map(this::dir).toList();
            List<Long> apart = new ArrayList<>();
            for (int at = 0; at < copies.size() - 1; at++) {
                apart.add(alone(copies.get(at), copies.subList(at + 1, copies.size())));
            }
            return apart;
        }

        /** @return the bytes of the files of a folder that none of the others holds under that name with that text */
        private long alone(@NonNull Path folder, @NonNull List<Path> others) {
            try (Stream<Path> walk = Files.walk(folder)) {
                long bytes = 0;
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    boolean shared = false;
                    for (Path other : others) {
                        Path same = other.resolve(folder.relativize(file).toString());
                        shared |= Files.isRegularFile(same) && Files.mismatch(file, same) < 0;
                    }
                    bytes += shared ? 0 : Files.size(file);
                }
                return bytes;
            } catch (IOException unread) {
                throw new UncheckedIOException(unread);
            }
        }

        /** As btrfs's verb: refused while the snapshot is not there, else the volume a copy of it. */
        @Override
        public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
            Consumer<String> during = DURING_REVERT.get();
            if (during != null) {
                during.accept(hostPath);
            }
            Path from = dir(snapshotPath);
            if (!Files.isDirectory(from)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_revert_failed")
                    .withArg("path", hostPath).withArg("backend", "btrfs")
                    .withArg("reason", snapshotPath + " is gone"));
            }
            boolean inPlace = IN_PLACE.containsKey(this.server + ":" + hostPath);
            destroy(hostPath);
            Path to = dir(hostPath);
            try (Stream<Path> walk = Files.walk(from)) {
                for (Path path : walk.toList()) {
                    Path copy = to.resolve(from.relativize(path).toString());
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copy);
                    } else {
                        Files.copy(path, copy);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (inPlace) {
                // A snapshot keeps the folder's own attributes, its in-place mark among them.
                IN_PLACE.put(this.server + ":" + hostPath, 0);
            }
            carryOwners(from, to);
            SEEN.add("revert " + hostPath);
        }

        @Override
        public void destroy(@NonNull String hostPath) {
            if (DESTROY_FAILS.contains(hostPath)) {
                throw new IllegalStateException("rm: cannot remove '" + hostPath + "': Device or resource busy");
            }
            IN_PLACE.remove(this.server + ":" + hostPath);
            Path directory = dir(hostPath);
            OWNED.keySet().removeIf(entry -> entry.startsWith(directory));
            if (!Files.exists(directory)) {
                return;
            }
            try (Stream<Path> walk = Files.walk(directory)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public @Nullable Boolean present(@NonNull String hostPath) {
            return Files.exists(dir(hostPath));
        }

        @Override
        public void pruneOwner(@NonNull String ownerPath) {
            Path directory = dir(ownerPath);
            try (Stream<Path> entries = Files.isDirectory(directory) ? Files.list(directory) : Stream.empty()) {
                if (Files.isDirectory(directory) && entries.findAny().isEmpty()) {
                    Files.delete(directory);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void own(@NonNull String hostPath, int uid) {
            give(dir(hostPath), uid, uid, 0700);
        }

        /** As the helper's volume-renumber: what the number owning the folder itself owns in it goes to {@code uid}. */
        @Override
        public void renumber(@NonNull String hostPath, int uid) {
            Path directory = dir(hostPath);
            Owned top = OWNED.get(directory);
            SEEN.add("renumber " + hostPath + " " + uid);
            if (top == null || top.uid() < PrivilegedHelper.MIN_OWNER_UID) {
                return;
            }
            OWNED.replaceAll((entry, owned) -> !entry.startsWith(directory) ? owned : new Owned(
                owned.uid() == top.uid() ? uid : owned.uid(), owned.gid() == top.uid() ? uid : owned.gid(),
                owned.mode()));
        }

        /** A copy of a folder keeps whose each entry is. */
        private void carryOwners(@NonNull Path from, @NonNull Path to) {
            Map.copyOf(OWNED).forEach((entry, owned) -> {
                if (entry.startsWith(from)) {
                    OWNED.put(to.resolve(from.relativize(entry).toString()), owned);
                }
            });
        }

        /** Notes the owner a folder's declaration gave it to, as {@code own <path> <uid>:<gid>}. */
        @Override
        public void ownAs(@NonNull String hostPath, int uid, int gid) {
            SEEN.add("own " + hostPath + " " + uid + ":" + gid);
        }

        @Override
        public void share(@NonNull String hostPath, int group) {
            if (SHARE_FAILS.contains(hostPath)) {
                throw new IllegalStateException("the fake host refused to give " + hostPath + " group " + group);
            }
            SEEN.add("share " + hostPath + " " + group);
        }

        /**
         * The machine's ledger, as the helper's volume-group arm keeps it: refused for a folder that is not there, the
         * number asked for when given (refused when another folder holds it), else the lowest number no folder holds.
         */
        @Override
        public int claimGroup(@NonNull String hostPath, @Nullable Integer own) {
            if (!Files.isDirectory(dir(hostPath))) {
                throw new IllegalStateException("claimed a group for " + hostPath + ", which is not there");
            }
            Map<String, Integer> ledger = SHARED_GROUPS.computeIfAbsent(this.server, name -> new LinkedHashMap<>());
            synchronized (ledger) {
                Integer held = ledger.get(hostPath);
                if (held != null && own != null && !held.equals(own)) {
                    throw new IllegalStateException(hostPath + " holds group " + held + " on this machine, not " + own);
                }
                if (held == null && own != null) {
                    if (ledger.containsValue(own)) {
                        throw new IllegalStateException("group " + own + " is held by another shared folder");
                    }
                    held = own;
                    ledger.put(hostPath, held);
                } else if (held == null) {
                    held = PrivilegedHelper.SHARED_GROUP_FIRST;
                    while (ledger.containsValue(held)) {
                        held++;
                    }
                    ledger.put(hostPath, held);
                }
                SEEN.add("group " + hostPath + " " + held);
                return held;
            }
        }

        /** The ledger's lines of folders on this fake host's own storage, as the helper lists only its own roots'. */
        @Override
        public @NonNull Map<String, Integer> sharedGroups() {
            Map<String, Integer> ledger = SHARED_GROUPS.getOrDefault(this.server, Map.of());
            Map<String, Integer> own = new LinkedHashMap<>();
            synchronized (ledger) {
                ledger.forEach((path, group) -> {
                    if (Files.isDirectory(dir(PosixPaths.parentOf(path)))) {
                        own.put(path, group);
                    }
                });
            }
            return own;
        }

        @Override
        public void mapGroup(@NonNull String hostPath) {
            if (!SHARED_GROUPS.getOrDefault(this.server, Map.of()).containsKey(hostPath)) {
                throw new IllegalStateException("mapped the group of " + hostPath + ", which the ledger does not name");
            }
            SEEN.add("map " + hostPath);
        }

        @Override
        public void mapInnerGroup(@NonNull String hostPath, int group) {
            SEEN.add("map " + hostPath + " " + group);
        }

        @Override
        public void releaseGroup(@NonNull String hostPath) {
            for (String root : UNMOUNTED) {
                if (hostPath.startsWith(root + "/")) {
                    throw new IllegalStateException(root + " is not mounted, so whether '" + hostPath
                        + "' is gone cannot be told");
                }
            }
            if (Files.exists(dir(hostPath))) {
                throw new IllegalStateException("released the group of " + hostPath + " while it is there");
            }
            SHARED_GROUPS.getOrDefault(this.server, new LinkedHashMap<>()).remove(hostPath);
            SEEN.add("release " + hostPath);
        }

        @Override
        public @NonNull InstanceFileSupport folderFiles() {
            return new FakeFolderFiles(FakeHostVolumes.this, this.server);
        }

        /** Answers each walk with the next of {@link #WALKS}, the helper's own text, read as a real host's is. */
        @Override
        public @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close,
                                              @Nullable String top, @Nullable String cursor, int mostEntries,
                                              int mostSeconds, @Nullable Instant since,
                                              AccessWalk.@NonNull Users users) {
            SEEN.add("walk " + hostPath + " " + (repair ? "repair" : "preview") + (close ? "-close" : "") + " " + top
                + " " + cursor + (since == null ? "" : " since " + since.getEpochSecond())
                + (users.isNone() ? "" : " names " + users.named() + " leaves " + users.leaving()));
            HostShell.Result answer = WALKS.poll();
            if (answer == null) {
                throw new IllegalStateException("walked " + hostPath + " with no walk the test scripted");
            }
            return AccessWalk.parse(answer);
        }

        @Override
        public @NonNull AccessReach reachAccess(@NonNull String hostPath, @NonNull List<AccessReach.Who> programs,
                                                @Nullable Instant before) {
            SEEN.add("reach " + hostPath + " " + programs);
            AccessReach answer = REACHES.poll();
            return answer != null ? answer : new AccessReach(List.of(), "no answer the test scripted");
        }

        /** Runs a real find or tar in the folder, its streams joined to the caller's. */
        private static void in(@NonNull Path folder, @NonNull String script, java.io.@Nullable InputStream in,
                               @Nullable OutputStream out) {
            try {
                Process ran = new ProcessBuilder("sh", "-c", script).directory(folder.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try (OutputStream fed = ran.getOutputStream()) {
                    if (in != null) in.transferTo(fed);
                }
                if (out != null) ran.getInputStream().transferTo(out);
                if (ran.waitFor() != 0) throw new IllegalStateException("The fake's " + script + " failed");
            } catch (IOException | InterruptedException failed) {
                throw new IllegalStateException(failed);
            }
        }

        @Override
        public boolean sharesInto(@NonNull String hostPath, @NonNull String below, @NonNull String target) {
            return !UNSHARED.contains(hostPath);
        }

        /** The helper's volume-split arm, sharing data where the test's own disk can. */
        @Override
        public void split(@NonNull SplitStep step, @NonNull String hostPath, @NonNull String below,
                          @NonNull String target, @Nullable String copy) {
            SEEN.add("split " + step + " " + hostPath + "/" + below);
            Consumer<SplitStep> during = DURING_SPLIT.get();
            if (during != null) during.accept(step);
            Path folder = dir(hostPath).resolve(below);
            String into = "'" + dir(target) + "/'";
            String take = "cp -a -u --reflink=auto -- . " + into;
            // What the folder does not hold the same goes from the volume first, as the helper's split_mirror.
            String mirror = "from=\"$PWD\"; (cd " + into + " && find . -mindepth 1 -depth | while read -r f; do"
                + " [ -d \"$from/$f\" ] || [ \"$(stat -c '%s %y' \"$from/$f\" 2>/dev/null)\" = \"$(stat -c '%s %y'"
                + " \"$f\")\" ] || rm -d -f -- \"$f\"; done) && ";
            switch (step) {
                case FILL -> in(dir(Objects.requireNonNull(copy)).resolve(below), mirror + take, null, null);
                case TAKE -> in(folder, take, null, null);
                case TAKE_FIRST -> in(folder, mirror + take, null, null);
                case BACK -> in(dir(target), "cp -a -n --reflink=auto -- . '" + folder + "/'", null, null);
                case CLEAR -> in(folder, "find . -mindepth 1 -delete", null, null);
            }
        }

        @Override
        public void listFiles(@NonNull String hostPath, @Nullable String below, @NonNull OutputStream sink,
                              long maxBytes) {
            Runnable during = DURING_LIST.get();
            if (during != null) during.run();
            in(below == null ? dir(hostPath) : dir(hostPath).resolve(below), "find . -printf '%y\\t%s\\t%T@\\t%C@\\t%U:%G:%m\\t%p\\0'", null, sink);
        }

        @Override
        public void readFiles(@NonNull String hostPath, long changedSince, @NonNull OutputStream sink) {
            in(dir(hostPath), "tar --numeric-owner --hard-dereference --newer=@" + changedSince + " -cf - .", null, sink);
        }

        @Override
        public void addFiles(@NonNull String hostPath, java.io.@NonNull InputStream tar) {
            in(dir(hostPath), "tar --no-same-owner -xpf -", tar, null);
        }

        @Override
        public long archive(@NonNull String snapshotPath, @NonNull OutputStream sink, long maxBytes) {
            SEEN.add("archive " + snapshotPath);
            Runnable watch = whileArchiving;
            if (watch != null) {
                watch.run();
            }
            Path directory = dir(snapshotPath);
            CountingOutputStream counted = new CountingOutputStream(sink);
            try (ZipOutputStream zip = new ZipOutputStream(counted); Stream<Path> walk = Files.walk(directory)) {
                Owned top = OWNED.get(directory);
                if (top != null) {
                    // The folder itself, as a tar's "./" carries it.
                    zip.putNextEntry(entryOf("./", top));
                    zip.closeEntry();
                }
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    zip.putNextEntry(entryOf(directory.relativize(file).toString(), OWNED.get(file)));
                    Files.copy(file, zip);
                    zip.closeEntry();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return counted.count();
        }

        /** @return a zip's entry carrying whose it is, where that is known, in an extra field of its own */
        private @NonNull ZipEntry entryOf(@NonNull String name, @Nullable Owned owned) {
            ZipEntry entry = new ZipEntry(name);
            if (owned != null) {
                entry.setExtra(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0x4F57)
                    .putShort((short) 12).putInt(owned.uid()).putInt(owned.gid()).putInt(owned.mode()).array());
            }
            return entry;
        }

        /** The zip {@link #archive} wrote, read back as a listing: each file by its path, its size and content its own. */
        @Override
        public Tar.@NonNull Listing listingOf(@NonNull Path archive) throws IOException {
            Map<String, Tar.Entry> entries = new LinkedHashMap<>();
            Map<String, String> contents = new LinkedHashMap<>();
            try (InputStream in = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(in)) {
                for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    byte[] content = zip.readAllBytes();
                    entries.put(entry.getName(), new Tar.Entry(entry.getName(), Tar.Kind.FILE, content.length, "",
                        0644, new Tar.Owner(0, 0), 0));
                    contents.put(entry.getName(), DigestAlgorithm.SHA_256.hex(content));
                }
            }
            return new Tar.Listing(entries, contents);
        }

        /**
         * As the helper's volume-write: only into an empty folder, confined or not alike here; a path of
         * {@link #RESTORE_FAILS}, or a folder fetched beside one ({@code <path>@unpack-..}), fails part way: after its
         * first entry is written.
         */
        @Override
        public void restore(@NonNull String hostPath, @NonNull InputStream source, @Nullable Integer ownerUid,
                            boolean confined) {
            Consumer<String> during = DURING_RESTORE.get();
            if (during != null) {
                during.accept(hostPath);
            }
            Path directory = dir(hostPath);
            if (Files.isDirectory(directory)) {
                try (Stream<Path> standing = Files.list(directory)) {
                    if (standing.findAny().isPresent()) {
                        throw new IllegalStateException("'" + hostPath + "' is not empty: content is put back only"
                            + " into an empty folder");
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            boolean fails = RESTORE_FAILS.removeIf(path -> hostPath.equals(path)
                || hostPath.startsWith(path + "@unpack-"));
            int written = 0;
            PushbackInputStream given = new PushbackInputStream(source, 1);
            try {
                int first = given.read();
                if (first >= 0) given.unread(first);
                if (first >= 0 && first != 'P') {
                    // A real tar: this fake's own archives are zips, which start with a P.
                    Files.createDirectories(directory);
                    in(directory, "tar --no-same-owner -xpf -", given, null);
                    return;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            try (ZipInputStream zip = new ZipInputStream(given)) {
                for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (fails && written > 0) {
                        throw new IllegalStateException("tar: ./dev/null: Cannot mknod: Operation not permitted");
                    }
                    Path file = directory.resolve(entry.getName()).normalize();
                    byte[] owner = entry.getExtra();
                    if (owner != null && owner.length == 16) {
                        ByteBuffer owned = ByteBuffer.wrap(owner).order(ByteOrder.LITTLE_ENDIAN).position(4);
                        give(file, ownerUid != null ? ownerUid : owned.getInt(4), ownerUid != null ? ownerUid
                            : owned.getInt(8), owned.getInt(12));
                    }
                    if (entry.isDirectory()) {
                        continue;
                    }
                    written++;
                    Files.createDirectories(file.getParent());
                    byte[] content = zip.readAllBytes();
                    if (content.length > 0 && ALTER_NEXT_RESTORE.compareAndSet(true, false)) {
                        content[0] ^= 1;
                    }
                    Files.write(file, content, StandardOpenOption.CREATE_NEW);
                }
                if (fails) {
                    throw new IllegalStateException("tar: ./dev/null: Cannot mknod: Operation not permitted");
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (ownerUid != null) {
                RESTORED_OWNERS.put(this.server + ":" + hostPath, ownerUid);
            }
        }

        /** A file system of this host's own at the root, a {@link #CLOSED} folder neither seen nor gone; the machine's own disk, without folders, while unmounted. */
        @Override
        public @Nullable RootFacts rootFacts(@NonNull String root, @NonNull Collection<String> folders) {
            if (UNMOUNTED.contains(root)) {
                return new RootFacts("ext4", "disk-of-" + this.server, "/", Set.of(), Set.copyOf(folders));
            }
            Set<String> seen = new HashSet<>();
            Set<String> gone = new HashSet<>();
            for (String folder : folders) {
                if (!CLOSED.contains(folder)) {
                    (Files.exists(dir(folder)) && !AWAY.contains(folder) ? seen : gone).add(folder);
                }
            }
            // The places of one drive of a pool lie on that drive, mounted at the folder named after its file system.
            boolean drive = root.endsWith("/" + PrivilegedHelper.PLACES_FOLDER);
            String mount = drive ? root.substring(0, root.lastIndexOf('/')) : root;
            return new RootFacts("btrfs", FILE_SYSTEMS.getOrDefault(root, drive
                ? mount.substring(mount.lastIndexOf('/') + 1) : "volumes-of-" + this.server), mount, seen, gone);
        }

        @Override
        public @Nullable DiskSpace space(@NonNull String path) {
            long free = this.availableBytes(path);
            long size = SIZE_UNDER.entrySet().stream().filter(area -> path.equals(area.getKey())
                || path.startsWith(area.getKey() + "/")).mapToLong(Map.Entry::getValue).findFirst().orElse(free);
            return free > 0 ? new DiskSpace(size, free) : null;
        }

        /** Unanswered for a folder given to an app's own user: this controller may not enter it, as df does. */
        @Override
        public long availableBytes(@NonNull String path) {
            Owned owned = OWNED.get(dir(path));
            if (owned != null && owned.mode() == 0700) {
                return -1;
            }
            for (Map.Entry<String, Long> area : FREE_UNDER.entrySet()) {
                if (path.equals(area.getKey()) || path.startsWith(area.getKey() + "/")) {
                    return area.getValue();
                }
            }
            return availableBytes;
        }
    }

    /** @return the uid a restore last gave the volume {@code hostPath} on the host {@code serverName}, null for none */
    public static @Nullable Integer restoredOwner(@NonNull String serverName, @NonNull String hostPath) {
        return RESTORED_OWNERS.get(serverName + ":" + hostPath);
    }
}
