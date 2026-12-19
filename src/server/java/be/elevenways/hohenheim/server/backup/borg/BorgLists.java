package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * THE read list of a Borg backup (design 7.2, ruling B3): every item of its archive read ONCE, whole, by one helper call,
 * kept on the backup staging disk, and every directory of it answered from there.
 *
 * AIDEV-NOTE: Borg indexes nothing by directory: listing one directory costs a read of the whole item stream (35 s at
 * 5,000,000 names), so a directory is never asked of Borg. One read per backup runs at a time and a second reader
 * joins it ({@link #open} while it runs is a STATE, {@link BeingRead}); a read that failed or was stopped keeps nothing,
 * because a list read in part could show a directory as complete when it is not.
 *
 * AIDEV-NOTE: the archive is untrusted input, a found one above all: every name is judged as it arrives ({@link
 * Parser}) and one that is absolute, climbs, is empty, holds a control character or lies below a link refuses the whole
 * list, never only itself (a directory missing a name would look complete). Its header names Borg's archive id, which
 * must be the backup row's at every open.
 *
 * AIDEV-NOTE: kept until nobody opened it for a day, until its backup goes, and oldest-opened first above
 * {@link #CAP_BYTES} in all ({@link #sweep}). The index (per directory its children's record offsets and its totals)
 * lives in memory while a list is in use, one offset per name and the totals per directory, and is let go after
 * {@link #INDEXED_UNOPENED} unopened; it is rebuilt from the kept records, never from Borg, at the next open, as
 * after a restart.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgLists {

    /** The most all kept lists may take on the staging disk together (ruling B3: about four 5,000,000-name backups). */
    static final long CAP_BYTES = 2L * 1024 * 1024 * 1024;

    /** How long a list nobody opens is kept. */
    static final Duration KEPT_UNOPENED = Duration.ofDays(1);

    /** How long the index of a kept list nobody opens stays in memory; the kept records stay on disk. */
    public static final Duration INDEXED_UNOPENED = Duration.ofMinutes(10);

    /** The line the helper prints between the archive's JSON and its items. */
    static final String BEGINS = "hohenheim-list-begins";

    private static final String FOLDER = "borg-lists";
    private static final String ITEMS = "items";
    private static final String HEAD = "head.json";
    private static final String ARCHIVE_ID = "archive_id";
    private static final String ARCHIVE = "archive";
    private static final String FILES = "files";
    private static final String READ_AT = "read_at";

    /** The longest name of one item Hohenheim shows: Linux's own PATH_MAX. */
    static final int MOST_PATH_BYTES = 4096;

    private static final JobRunnerGroup.Member READERS =
        RuntimeJobs.GROUP.member("hh-borg-lists", JobRunnerGroup.StopMode.CANCEL);

    private static final Map<Integer, Reading> READING = new ConcurrentHashMap<>();
    private static final Map<Integer, NotRead> FAILED = new ConcurrentHashMap<>();
    private static final Map<Integer, Listed> OPEN = new ConcurrentHashMap<>();

    private BorgLists() {
    }

    // -- one item ------------------------------------------------------------------------------------------------------

    /**
     * One item as Borg listed it.
     *
     * @param path     its path in the browse tree: the archive's path with a leading slash
     * @param type     Borg's type character: {@code -} file, {@code d} directory, {@code l} link, others special
     * @param mode     its permission bits as 4 octal digits
     * @param size     the bytes of a file, 0 for anything else
     * @param modified epoch seconds
     * @param broken   whether Borg calls it broken (all-zero replacement chunks)
     */
    public record Item(@NonNull String path, char type, @NonNull String mode, long size, long modified,
                       boolean broken) {

        /** @return its last part */
        public @NonNull String name() {
            return this.path.substring(this.path.lastIndexOf('/') + 1);
        }

        /** @return what kind of node it is, never followed */
        public @NonNull FilesystemNodeKind kind() {
            return switch (this.type) {
                case '-' -> FilesystemNodeKind.FILE;
                case 'd' -> FilesystemNodeKind.DIRECTORY;
                case 'l' -> FilesystemNodeKind.SYMLINK;
                default -> FilesystemNodeKind.OTHER;
            };
        }
    }

    /** A list Hohenheim refuses to show: a record it cannot read, or a name that could reach outside its folder. */
    public static final class Refused extends IOException {

        private final @NonNull String why;

        Refused(@NonNull String why) {
            super("the list names " + why);
            this.why = why;
        }

        /** @return what it names, as a reader reads it */
        public @NonNull String why() {
            return this.why;
        }
    }

    /**
     * Reads one record's fields.
     *
     * @throws Refused when it is no record Borg's format gives, or its name is one no folder may hold
     */
    static @NonNull Item parse(byte @NonNull [] record, int length) throws Refused {
        String text = new String(record, 0, length, StandardCharsets.UTF_8);
        String[] fields = text.split(" ", 6);
        if (fields.length != 6 || fields[0].length() != 1 || fields[1].length() != 10) {
            throw new Refused("a record that is not Borg's: " + printable(text));
        }
        long size;
        try {
            size = Long.parseLong(fields[2]);
        } catch (NumberFormatException unread) {
            throw new Refused("a size that is not one: " + printable(fields[2]));
        }
        if (size < 0) {
            throw new Refused("a size below zero");
        }
        String path = fields[5];
        requireSafe(path);
        char type = fields[0].charAt(0);
        return new Item("/" + path, type, octal(fields[1]), type == '-' ? size : 0, epochOf(fields[3]),
            "broken".equals(fields[4]));
    }

    /**
     * Refuses a name that is absolute, climbs, has an empty or dot part, holds a control character or is longer than any
     * path: Borg stores none of them for a folder it read, so an archive naming one was not made from a folder.
     */
    static void requireSafe(@NonNull String path) throws Refused {
        if (path.isEmpty() || path.getBytes(StandardCharsets.UTF_8).length > MOST_PATH_BYTES) {
            throw new Refused("an empty or overlong path");
        }
        if (path.startsWith("/")) {
            throw new Refused("an absolute path: " + printable(path));
        }
        if (path.chars().anyMatch(Character::isISOControl)) {
            throw new Refused("a path with a control character: " + printable(path));
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new Refused("a path that climbs or has an empty part: " + printable(path));
            }
        }
    }

    /** @return the text with every control character shown as {@code ?}, at most 200 characters */
    private static @NonNull String printable(@NonNull String text) {
        String shown = text.codePoints().map(point -> Character.isISOControl(point) ? '?' : point)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return shown.length() > 200 ? shown.substring(0, 200) + "..." : shown;
    }

    /** @return Borg's {@code -rwxr-sr-x} as {@code 2755} */
    static @NonNull String octal(@NonNull String mode) throws Refused {
        int bits = 0;
        String expected = "rwxrwxrwx";
        for (int at = 0; at < 9; at++) {
            char given = mode.charAt(at + 1);
            boolean execute = at % 3 == 2;
            if (given == expected.charAt(at) || execute && (given == 's' || given == 't')) {
                bits |= 1 << (8 - at);
            } else if (given != '-' && !(execute && (given == 'S' || given == 'T'))) {
                throw new Refused("a mode that is not one: " + printable(mode));
            }
            if (execute && (given == 's' || given == 'S' || given == 't' || given == 'T')) {
                bits |= switch (at) {
                    case 2 -> 04000;
                    case 5 -> 02000;
                    default -> 01000;
                };
            }
        }
        return String.format("%04o", bits);
    }

    /** @return the epoch seconds of Borg's {@code isomtime}: its own offset, else the helper's zone, UTC */
    private static long epochOf(@NonNull String isomtime) throws Refused {
        try {
            if (isomtime.length() > 19 && isomtime.substring(19).matches(".*[+Z-].*")) {
                return OffsetDateTime.parse(isomtime).toEpochSecond();
            }
            return LocalDateTime.parse(isomtime).toEpochSecond(ZoneOffset.UTC);
        } catch (DateTimeParseException unread) {
            throw new Refused("a time that is not one: " + printable(isomtime));
        }
    }

    // -- the index -----------------------------------------------------------------------------------------------------

    /** What one directory holds below it, its own record apart. */
    static final class Totals {
        long bytes;
        long entries;
        long newest;
        long offset = -1;
        long[] children = new long[0];
        int childCount;
        Set<String> implied;

        void child(long offset) {
            if (this.childCount == this.children.length) {
                this.children = Arrays.copyOf(this.children, Math.max(8, this.childCount * 2));
            }
            this.children[this.childCount++] = offset;
        }
    }

    /**
     * Splits the stream of NUL-ended records, judging each, writing it to the kept file and indexing it: per directory
     * its children's offsets, its bytes, its entries and its newest change.
     */
    static final class Parser {

        private final OutputStream out;
        private final ByteArrayOutputStream record = new ByteArrayOutputStream(256);
        private final Map<String, Totals> directories = new HashMap<>();
        private final Set<String> links = new HashSet<>();
        private final AtomicLong files;
        private long offset;
        private long items;

        Parser(@NonNull OutputStream out, @NonNull AtomicLong files) {
            this.out = out;
            this.files = files;
            this.directories.put("/", new Totals());
        }

        void accept(byte @NonNull [] bytes, int from, int length) throws IOException {
            for (int at = from; at < from + length; at++) {
                byte one = bytes[at];
                if (one != 0) {
                    if (this.record.size() > MOST_PATH_BYTES + 256) {
                        throw new Refused("a record longer than any path");
                    }
                    this.record.write(one);
                    continue;
                }
                byte[] whole = this.record.toByteArray();
                this.record.reset();
                Item item = parse(whole, whole.length);
                this.out.write(whole);
                this.out.write(0);
                this.index(item, this.offset);
                this.offset += whole.length + 1L;
            }
        }

        private void index(@NonNull Item item, long at) throws Refused {
            this.items++;
            String path = item.path();
            String parent = parentOf(path);
            if (item.kind() == FilesystemNodeKind.DIRECTORY) {
                Totals own = this.directories.computeIfAbsent(path, key -> new Totals());
                if (own.offset >= 0) {
                    throw new Refused("a directory twice: " + printable(path));
                }
                own.offset = at;
                own.newest = Math.max(own.newest, item.modified());
            } else if (item.kind() == FilesystemNodeKind.SYMLINK) {
                this.links.add(path);
            }
            if (item.kind() == FilesystemNodeKind.FILE) {
                this.files.incrementAndGet();
            }
            this.directoryOf(parent).child(at);
            for (String above = parent; ; above = parentOf(above)) {
                Totals totals = this.directoryOf(above);
                totals.entries++;
                totals.bytes += item.size();
                totals.newest = Math.max(totals.newest, item.modified());
                if ("/".equals(above)) {
                    break;
                }
            }
        }

        /** @return the directory's totals, made and linked into its parent as implied when nothing listed it yet */
        private @NonNull Totals directoryOf(@NonNull String path) {
            Totals totals = this.directories.get(path);
            if (totals != null) {
                return totals;
            }
            totals = new Totals();
            this.directories.put(path, totals);
            if (!"/".equals(path)) {
                Totals parent = this.directoryOf(parentOf(path));
                if (parent.implied == null) {
                    parent.implied = new HashSet<>();
                }
                parent.implied.add(path.substring(path.lastIndexOf('/') + 1));
            }
            return totals;
        }

        /**
         * @return the index, once every record ended whole
         * @throws Refused when the stream ended inside a record, or a name lies below a link
         */
        @NonNull Map<String, Totals> finish() throws Refused {
            if (this.record.size() > 0) {
                throw new Refused("a record cut off at its end");
            }
            for (String link : this.links) {
                if (this.directories.containsKey(link)) {
                    throw new Refused("a path below a link: " + printable(link));
                }
            }
            return this.directories;
        }

        long items() {
            return this.items;
        }
    }

    /** @return the parent of a browse path, {@code /} for a top one */
    static @NonNull String parentOf(@NonNull String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    // -- one kept list -------------------------------------------------------------------------------------------------

    /** One backup's list, read whole and indexed. */
    public static final class Listed {

        private final int backupId;
        private final @NonNull Path folder;
        private final @NonNull String archiveId;
        private final long files;
        private final @NonNull Instant readAt;
        private final @NonNull Map<String, Totals> directories;
        private final @NonNull RandomAccessFile items;
        private volatile @NonNull Instant opened = Now.instant();

        private Listed(int backupId, @NonNull Path folder, @NonNull String archiveId, long files,
                       @NonNull Instant readAt, @NonNull Map<String, Totals> directories) throws IOException {
            this.backupId = backupId;
            this.folder = folder;
            this.archiveId = archiveId;
            this.files = files;
            this.readAt = readAt;
            this.directories = directories;
            this.items = new RandomAccessFile(folder.resolve(ITEMS).toFile(), "r");
        }

        /** @return the backup it lists */
        public int backupId() {
            return this.backupId;
        }

        /** @return when it was read from the repository */
        public @NonNull Instant readAt() {
            return this.readAt;
        }

        /** @return the regular files it holds */
        public long files() {
            return this.files;
        }

        /**
         * @return where browsing starts: each folder of the app the archive holds ({@code /data/<folder>}), or, for an
         *         archive holding none, its own top directories (ruling B7)
         */
        public @NonNull List<String> roots() {
            Totals data = this.directories.get("/data");
            List<String> roots = new ArrayList<>();
            for (Item child : this.childrenOrEmpty(data != null ? "/data" : "/")) {
                if (child.kind() == FilesystemNodeKind.DIRECTORY) {
                    roots.add(child.path());
                }
            }
            roots.sort(Comparator.naturalOrder());
            return roots;
        }

        /**
         * @return the item at a browse path, a directory implied by its children drawn as one; null when nothing is
         *         there
         */
        public @Nullable Item stat(@NonNull String path) throws IOException {
            if ("/".equals(path)) {
                return implied("/");
            }
            String parent = parentOf(path);
            Totals above = this.directories.get(parent);
            if (above == null) {
                return null;
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            Totals own = this.directories.get(path);
            if (own != null && own.offset >= 0) {
                return this.read(own.offset);
            }
            if (own != null) {
                return implied(path);
            }
            for (int at = 0; at < above.childCount; at++) {
                Item child = this.read(above.children[at]);
                if (child.name().equals(name)) {
                    return child;
                }
            }
            return null;
        }

        /** @return how many immediate children a directory has, listed and implied; none for a path that is none */
        public int childrenOf(@NonNull String directory) {
            Totals totals = this.directories.get(directory);
            return totals == null ? 0 : totals.childCount + (totals.implied == null ? 0 : totals.implied.size());
        }

        /**
         * @return a directory's immediate children, listed and implied
         * @throws IOException when it holds more than {@code most}: a list cut short would read like a whole one
         */
        public @NonNull List<Item> list(@NonNull String directory, int most) throws IOException {
            if (this.childrenOf(directory) > most) {
                throw new IOException("directory " + directory + " holds more than " + most + " entries");
            }
            return this.childrenOrEmpty(directory);
        }

        private @NonNull List<Item> childrenOrEmpty(@NonNull String directory) {
            Totals totals = this.directories.get(directory);
            List<Item> children = new ArrayList<>();
            if (totals == null) {
                return children;
            }
            try {
                for (int at = 0; at < totals.childCount; at++) {
                    children.add(this.read(totals.children[at]));
                }
            } catch (IOException unread) {
                throw new IllegalStateException("The kept list of backup " + this.backupId + " cannot be read", unread);
            }
            if (totals.implied != null) {
                String prefix = "/".equals(directory) ? "/" : directory + "/";
                for (String name : totals.implied) {
                    Totals own = this.directories.get(prefix + name);
                    if (own != null && own.offset < 0) {
                        children.add(this.implied(prefix + name));
                    }
                }
            }
            return children;
        }

        /** @return the bytes of the files below a directory, null for a path that is none */
        public @Nullable Long bytesBelow(@NonNull String directory) {
            Totals totals = this.directories.get(directory);
            return totals == null ? null : totals.bytes;
        }

        /** @return how many entries a fetch of the path writes: itself and everything below it */
        public long entriesOf(@NonNull String path) {
            Totals totals = this.directories.get(path);
            return 1 + (totals == null ? 0 : totals.entries);
        }

        private @NonNull Item implied(@NonNull String path) {
            Totals totals = this.directories.get(path);
            return new Item(path, 'd', "0755", 0, totals == null ? 0 : totals.newest, false);
        }

        private synchronized @NonNull Item read(long offset) throws IOException {
            // Most records are short: a small read first, grown only for a long name.
            byte[] buffer = new byte[512];
            this.items.seek(offset);
            int length = 0;
            while (true) {
                if (length == buffer.length) {
                    if (buffer.length >= MOST_PATH_BYTES + 512) {
                        throw new IOException("a kept record is longer than any");
                    }
                    buffer = Arrays.copyOf(buffer, MOST_PATH_BYTES + 512);
                }
                int got = this.items.read(buffer, length, buffer.length - length);
                if (got < 0) {
                    throw new IOException("the kept list ends inside a record");
                }
                for (int at = length; at < length + got; at++) {
                    if (buffer[at] == 0) {
                        return parse(buffer, at);
                    }
                }
                length += got;
            }
        }

        private synchronized void close() {
            try {
                this.items.close();
            } catch (IOException unclosed) {
                Blast.log("BORG: could not close the kept list of backup", this.backupId, "-", unclosed.getMessage());
            }
        }
    }

    // -- reading -------------------------------------------------------------------------------------------------------

    /** A read running now, which every opener joins. */
    private static final class Reading {
        final @NonNull Instant since = Now.instant();
        final @NonNull AtomicLong files = new AtomicLong();
        final @NonNull CompletableFuture<Listed> done = new CompletableFuture<>();
        final BorgRuns.@NonNull Stopper stop = new BorgRuns.Stopper();
        final @NonNull String storage;
        final @Nullable Long total;
        final @NonNull Microcopy app;

        Reading(@NonNull String storage, @Nullable Long total, @NonNull Microcopy app) {
            this.storage = storage;
            this.total = total;
            this.app = app;
        }
    }

    /** The list is being read now: a state, said as the line of board FO144 4f. */
    public static final class BeingRead extends IOException {

        private final transient @NonNull Microcopy words;

        BeingRead(@NonNull Reading reading) {
            super("the list is being read");
            Microcopy line = reading.total != null
                ? HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_reading_of").withArg("total", reading.total)
                : HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_reading");
            this.words = line.withArg("storage", reading.storage).withArg("since", reading.since)
                .withArg("files", reading.files.get());
        }

        /** @return since when, from where and how far */
        public @NonNull Microcopy words() {
            return this.words;
        }
    }

    /** The last read of the list failed or was stopped: nothing of it is shown, the alert of board FO144 4f says why. */
    public static final class NotRead extends IOException {

        private final transient @NonNull Microcopy title;
        private final transient @NonNull Microcopy body;

        NotRead(@NonNull Microcopy title, @NonNull Microcopy body) {
            super("the list was not read");
            this.title = title;
            this.body = body;
        }

        public @NonNull Microcopy title() {
            return this.title;
        }

        public @NonNull Microcopy body() {
            return this.body;
        }
    }

    /**
     * The backup's list, kept or read now.
     *
     * @return the list, read whole
     * @throws BeingRead while a read runs, this call having started one when none did
     * @throws NotRead   when the last read failed, until {@link #again}
     * @throws Violations when the backup lies in no Borg repository
     */
    public static @NonNull Listed open(@NonNull Row backup) throws IOException {
        int backupId = backup.get(InstanceBackupModel.ID);
        Listed listed = kept(backup);
        if (listed != null) {
            return listed;
        }
        NotRead failed = FAILED.get(backupId);
        if (failed != null) {
            throw failed;
        }
        throw new BeingRead(start(backup));
    }

    /**
     * {@link #open}, waiting for a read that runs or that this call starts.
     *
     * @throws NotRead when the read failed or was stopped
     */
    public static @NonNull Listed await(@NonNull Row backup) throws IOException {
        Listed listed = kept(backup);
        if (listed != null) {
            return listed;
        }
        FAILED.remove((Integer) backup.get(InstanceBackupModel.ID));
        try {
            return start(backup).done.get();
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new IOException("stopped while the list was read", stopping);
        } catch (ExecutionException failed) {
            throw failed.getCause() instanceof IOException read ? read : new IOException(failed.getCause());
        }
    }

    /** Forgets why the last read of a backup's list failed, so the next open reads it again. */
    public static void again(int backupId) {
        FAILED.remove(backupId);
    }

    /**
     * Ends the read of a backup's list that runs now; it keeps nothing.
     *
     * @return whether one ran
     */
    public static boolean stopReading(int backupId) {
        Reading reading = READING.get(backupId);
        if (reading != null) {
            reading.stop.run();
        }
        return reading != null;
    }

    /** Removes a backup's list with its backup: kept, open and remembered alike. */
    public static void drop(int backupId) {
        Listed open = OPEN.remove(backupId);
        if (open != null) {
            open.close();
        }
        FAILED.remove(backupId);
        Path folder = folderOf(backupId);
        try {
            if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
                FileTrees.delete(folder);
            }
        } catch (IOException unremoved) {
            Blast.log("BORG: could not remove the kept list of backup", backupId, "-", unremoved.getMessage());
        }
    }

    /** @return the kept list when it is one of this archive, null when there is none */
    private static @Nullable Listed kept(@NonNull Row backup) throws IOException {
        int backupId = backup.get(InstanceBackupModel.ID);
        requireBorg(backup);
        sweep(Now.instant(), backupId);
        Listed listed = OPEN.get(backupId);
        if (listed == null) {
            listed = load(backupId, String.valueOf((Object) backup.get(InstanceBackupModel.REMOTE_KEY)));
        }
        if (listed == null) {
            return null;
        }
        Object recorded = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_ARCHIVE_ID);
        if (recorded != null && !String.valueOf(recorded).equals(listed.archiveId)) {
            // Another archive under the same name: this list never answers for it.
            listed.close();
            drop(backupId);
            return null;
        }
        listed.opened = Now.instant();
        Listed prior = OPEN.putIfAbsent(backupId, listed);
        if (prior != null && prior != listed) {
            // Another opener indexed it at the same time: one index stays, the other's file is closed.
            listed.close();
            listed = prior;
            listed.opened = Now.instant();
        }
        try {
            Files.setLastModifiedTime(listed.folder.resolve(HEAD), FileTime.from(Now.instant()));
        } catch (IOException untouched) {
            Blast.log("BORG: could not mark the list of backup", backupId, "opened -", untouched.getMessage());
        }
        return listed;
    }

    /**
     * @return the list kept on disk for the backup's archive, indexed again from its records; null when none is whole,
     *         when a read replaces it now, or when it lists another archive (a folder an earlier database left)
     */
    private static @Nullable Listed load(int backupId, @NonNull String archive) throws IOException {
        Path folder = folderOf(backupId);
        Path head = folder.resolve(HEAD);
        if (READING.containsKey(backupId) || !Files.isRegularFile(head, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Map<String, Object> facts = RawValues.map(new Dry().parse(Files.readString(head)));
            if (!archive.equals(facts.get(ARCHIVE))) {
                drop(backupId);
                return null;
            }
            Parser parser = new Parser(OutputStream.nullOutputStream(), new AtomicLong());
            byte[] buffer = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(folder.resolve(ITEMS))) {
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    parser.accept(buffer, 0, read);
                }
            }
            return new Listed(backupId, folder, String.valueOf(facts.get(ARCHIVE_ID)),
                facts.get(FILES) instanceof Number count ? count.longValue() : 0,
                Instant.parse(String.valueOf(facts.get(READ_AT))), parser.finish());
        } catch (NoSuchFileException | FileNotFoundException gone) {
            // A read that began after the check above replaces the folder: its list is the one to wait for.
            return null;
        } catch (Refused damaged) {
            Blast.log("BORG: the kept list of backup", backupId, "is damaged and is read again -", damaged.why());
            drop(backupId);
            return null;
        }
    }

    /** @return the read of the backup's list running now, this call having started it when none ran */
    private static @NonNull Reading start(@NonNull Row backup) {
        int backupId = backup.get(InstanceBackupModel.ID);
        Row storage = Objects.requireNonNull(storageOf(backup));
        Object total = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
            .get(InstanceBackupModel.SUMMARY_FILES);
        Reading fresh = new Reading(String.valueOf((Object) storage.get(BackupTargetModel.NAME)),
            total instanceof Number count ? count.longValue() : null, appOf(backup));
        Reading running = READING.putIfAbsent(backupId, fresh);
        if (running != null) {
            return running;
        }
        FAILED.remove(backupId);
        Datasource datasource = Db.currentOrDefault();
        READERS.get().fireAndForget(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BOOT,
            () -> HandlerSupport.inScope(datasource, () -> {
                try {
                    Row row = Models.get(InstanceBackupModel.class).findById(backupId);
                    Listed listed = read(Objects.requireNonNull(row, "the backup"), fresh);
                    Listed prior = OPEN.putIfAbsent(backupId, listed);
                    if (prior != null && prior != listed) {
                        listed.close();
                        listed = prior;
                    }
                    fresh.done.complete(listed);
                } catch (NotRead failed) {
                    FAILED.put(backupId, failed);
                    fresh.done.completeExceptionally(failed);
                } catch (IOException | RuntimeException failed) {
                    NotRead said = new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                        .withArg("storage", fresh.storage), HohenheimMicrocopy.INSTANCE_FILES
                        .of("borg_list_failed").withArg("files", fresh.files.get()).withArg("app", fresh.app)
                        .withArg("reason", Microcopy.literal(String.valueOf(failed.getMessage()))));
                    FAILED.put(backupId, said);
                    fresh.done.completeExceptionally(said);
                } finally {
                    READING.remove(backupId);
                }
            })));
        return fresh;
    }

    /**
     * Reads the backup's list from its repository in one helper call, in the repository's reading turn, named so a
     * waiting writer says it and a person may end it; keeps it only when read whole.
     */
    private static @NonNull Listed read(@NonNull Row backup, @NonNull Reading reading) throws IOException {
        int backupId = backup.get(InstanceBackupModel.ID);
        String archive = String.valueOf((Object) backup.get(InstanceBackupModel.REMOTE_KEY));
        if (!BorgBackups.OUR_NAME.matcher(archive).matches()) {
            throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                .withArg("storage", reading.storage), HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_refused")
                .withArg("why", "its name is not one Hohenheim gives"));
        }
        BorgBackups.Repository repository = BorgBackups.repositoryOf(Objects.requireNonNull(storageOf(backup)),
            HostModel.LOCAL_HOST_NAME);
        Path folder = folderOf(backupId);
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
            FileTrees.delete(folder);
        }
        Files.createDirectories(folder.getParent());
        Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        boolean kept = false;
        try {
            Header header = new Header();
            Parser parser;
            BorgHelper.Outcome outcome;
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(folder.resolve(ITEMS)))) {
                parser = new Parser(file, reading.files);
                header.parser = parser;
                Microcopy what = HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_reader")
                    .withArg("backup", InstanceBackupModel.title(backup));
                outcome = BorgRuns.reading(repository.address(), what, backupId, () -> stopReading(backupId),
                    () -> BorgHelper.drain(repository.serverName(), repository.address(), repository.pinned(),
                        repository.secrets(), List.of("hohenheim-list", BorgHelper.ARCHIVE_PREFIX + archive), header,
                        CAP_BYTES, reading.stop));
            } catch (Refused refused) {
                throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                    .withArg("storage", reading.storage), HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_refused")
                    .withArg("why", refused.why()));
            } catch (IOException silent) {
                throw silent(repository, reading, Microcopy.literal(String.valueOf(silent.getMessage())));
            }
            if (outcome.stopped()) {
                throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                    .withArg("storage", reading.storage), HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_stopped")
                    .withArg("files", reading.files.get()).withArg("app", reading.app));
            }
            if (outcome.exitCode() != 0) {
                String said = BorgBackups.messagesOf(outcome.errors());
                Blast.log("BORG: the list of backup", backupId, "was not read, exit", outcome.exitCode(), "-", said);
                if (outcome.exitCode() == 80 || outcome.exitCode() == 81 || said.contains("Connection closed")
                        || said.contains("Timeout, server") || said.contains("Broken pipe")) {
                    throw silent(repository, reading, BorgBackups.failureWords(outcome));
                }
                throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                    .withArg("storage", reading.storage), HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed")
                    .withArg("files", reading.files.get()).withArg("app", reading.app)
                    .withArg("reason", BorgBackups.failureWords(outcome)));
            }
            Map<String, Totals> directories;
            try {
                directories = parser.finish();
            } catch (Refused refused) {
                throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                    .withArg("storage", reading.storage), HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_refused")
                    .withArg("why", refused.why()));
            }
            String archiveId = header.archiveId(archive);
            Object recorded = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_ARCHIVE_ID);
            if (archiveId == null || recorded != null && !recorded.equals(archiveId)) {
                throw new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_failed_title")
                    .withArg("storage", reading.storage), HohenheimMicrocopy.VIOLATIONS
                    .of("borg_restore_archive_changed").withArg("storage", reading.storage).withArg("archive", archive));
            }
            Instant readAt = Now.instant();
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put(ARCHIVE_ID, archiveId);
            facts.put(ARCHIVE, archive);
            facts.put(FILES, reading.files.get());
            facts.put(READ_AT, readAt.toString());
            Files.writeString(folder.resolve(HEAD), Json.stringify(facts));
            Listed listed = new Listed(backupId, folder, archiveId, reading.files.get(), readAt, directories);
            kept = true;
            Blast.log("BORG: read the list of backup", backupId, ":", parser.items(), "items,", reading.files.get(),
                "files, in", Duration.between(reading.since, readAt).toMillis(), "ms");
            return listed;
        } finally {
            if (!kept && Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
                FileTrees.delete(folder);
            }
        }
    }

    /**
     * @return the alert of a repository that stopped answering while its list was read (board FO144 4f); what Borg
     *         said goes to the log, as the board's alert names only when and how far
     */
    private static @NonNull NotRead silent(BorgBackups.@NonNull Repository repository, @NonNull Reading reading,
                                           @NonNull Microcopy said) {
        Blast.log("BORG: the repository", repository.storage(), "stopped answering while a list was read -", said);
        Microcopy body = reading.total != null
            ? HohenheimMicrocopy.INSTANCE_FILES.of("borg_browse_silent_of").withArg("total", reading.total)
            : HohenheimMicrocopy.INSTANCE_FILES.of("borg_browse_silent");
        return new NotRead(HohenheimMicrocopy.INSTANCE_FILES.of("borg_browse_silent_title")
            .withArg("storage", reading.storage), body.withArg("host", repository.address().host())
            .withArg("at", Now.instant()).withArg("files", reading.files.get()).withArg("app", reading.app));
    }

    /** The helper's output: the archive's JSON line, the line {@link #BEGINS}, then the records the parser takes. */
    private static final class Header extends OutputStream {

        private final ByteArrayOutputStream head = new ByteArrayOutputStream();
        private @Nullable Parser parser;
        private boolean begun;

        @Override
        public void write(int one) throws IOException {
            this.write(new byte[]{(byte) one}, 0, 1);
        }

        @Override
        public void write(byte @NonNull [] bytes, int from, int length) throws IOException {
            int at = from;
            int end = from + length;
            while (!this.begun && at < end) {
                byte one = bytes[at];
                this.head.write(one);
                at++;
                if (this.head.size() > 1024 * 1024) {
                    throw new Refused("an archive entry longer than any");
                }
                if (one == '\n' && this.head.toString(StandardCharsets.UTF_8).endsWith("\n" + BEGINS + "\n")) {
                    this.begun = true;
                }
            }
            if (at < end) {
                Objects.requireNonNull(this.parser).accept(bytes, at, end - at);
            }
        }

        /** @return the id Borg gives the named archive in its JSON, null when it names none or several */
        @Nullable String archiveId(@NonNull String archive) {
            if (!this.begun) {
                return null;
            }
            String text = this.head.toString(StandardCharsets.UTF_8);
            String json = text.substring(0, text.length() - BEGINS.length() - 2).strip();
            String found = null;
            int named = 0;
            try {
                for (Object each : RawValues.list(RawValues.map(new Dry().parse(json)).get("archives"))) {
                    Map<String, Object> entry = RawValues.map(each);
                    if (archive.equals(entry.get("name")) || archive.equals(entry.get("archive"))) {
                        found = entry.get("id") == null ? null : String.valueOf(entry.get("id"));
                        named++;
                    }
                }
            } catch (RuntimeException unread) {
                return null;
            }
            return named == 1 ? found : null;
        }
    }

    // -- keeping -------------------------------------------------------------------------------------------------------

    /**
     * Removes the kept lists nobody opened for a day, those whose backup is gone or no longer complete, and the
     * oldest-opened while all of them take more than {@link #CAP_BYTES}; never the one being opened, nor one being read.
     */
    static void sweep(@NonNull Instant now, int opening) {
        // An index nobody used for a while goes, the one being opened too: it is indexed again from its kept file.
        for (Map.Entry<Integer, Listed> open : List.copyOf(OPEN.entrySet())) {
            if (open.getValue().opened.plus(INDEXED_UNOPENED).isBefore(now)
                    && OPEN.remove(open.getKey(), open.getValue())) {
                open.getValue().close();
            }
        }
        Path root = rootFolder();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<Integer, Path> folders = new LinkedHashMap<>();
        try (Stream<Path> listed = Files.list(root)) {
            for (Path folder : listed.toList()) {
                String name = folder.getFileName().toString();
                if (name.matches("bk[0-9]{1,9}")) {
                    folders.put(Integer.valueOf(name.substring(2)), folder);
                }
            }
        } catch (IOException unread) {
            Blast.log("BORG: could not read the kept lists -", unread.getMessage());
            return;
        }
        if (folders.isEmpty()) {
            return;
        }
        Set<Integer> standing = new HashSet<>();
        for (Row row : Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.ID.in(List.copyOf(folders.keySet()))).all()) {
            if (InstanceBackupModel.isRestorable(row)) {
                standing.add(row.get(InstanceBackupModel.ID));
            }
        }
        record Kept(int id, Instant opened, long bytes) {
        }
        List<Kept> kept = new ArrayList<>();
        long total = 0;
        for (Map.Entry<Integer, Path> each : folders.entrySet()) {
            int id = each.getKey();
            Kept[] found = {null};
            dropUnlessRead(id, () -> {
                Path head = each.getValue().resolve(HEAD);
                Instant opened;
                long bytes;
                try {
                    opened = Files.getLastModifiedTime(head, LinkOption.NOFOLLOW_LINKS).toInstant();
                    bytes = Files.size(each.getValue().resolve(ITEMS));
                } catch (IOException incomplete) {
                    // No head: a read that did not end whole and is not running, which keeps nothing.
                    return true;
                }
                if (!standing.contains(id) || id != opening && opened.plus(KEPT_UNOPENED).isBefore(now)) {
                    return true;
                }
                found[0] = new Kept(id, opened, bytes);
                return false;
            });
            if (found[0] != null) {
                kept.add(found[0]);
                total += found[0].bytes();
            }
        }
        kept.sort(Comparator.comparing(Kept::opened));
        for (Kept oldest : kept) {
            if (total <= CAP_BYTES) {
                break;
            }
            if (oldest.id() != opening) {
                // Only the list judged oldest: one read again since is another list.
                boolean dropped = dropUnlessRead(oldest.id(), () -> {
                    try {
                        return Files.getLastModifiedTime(folderOf(oldest.id()).resolve(HEAD),
                            LinkOption.NOFOLLOW_LINKS).toInstant().equals(oldest.opened());
                    } catch (IOException gone) {
                        return false;
                    }
                });
                if (dropped) {
                    total -= oldest.bytes();
                }
            }
        }
    }

    /**
     * Drops a backup's kept list when {@code due} says so and no read of it runs, judged and dropped as one step.
     *
     * AIDEV-NOTE: {@link ConcurrentHashMap#compute} holds READING's entry of the backup while {@code due} judges and
     * the folder goes, so a read cannot start between the judging and the drop ({@link #start} waits on its
     * putIfAbsent). Neither {@code due} nor {@link #drop} may touch READING.
     */
    private static boolean dropUnlessRead(int backupId, @NonNull BooleanSupplier due) {
        boolean[] dropped = {false};
        READING.compute(backupId, (id, running) -> {
            if (running == null && due.getAsBoolean()) {
                drop(id);
                dropped[0] = true;
            }
            return running;
        });
        return dropped[0];
    }

    private static @NonNull Path rootFolder() {
        return InstanceBackups.stagingRoot().resolve(FOLDER);
    }

    private static @NonNull Path folderOf(int backupId) {
        return rootFolder().resolve("bk" + backupId);
    }

    /** @throws Violations when the backup lies in no Borg repository */
    private static void requireBorg(@NonNull Row backup) {
        if (!BorgBackups.isBorg(storageOf(backup))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_browse_not_borg"));
        }
    }

    private static @Nullable Row storageOf(@NonNull Row backup) {
        Integer storageId = backup.get(InstanceBackupModel.TARGET_ID);
        return storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
    }

    /** @return the backup's app by name, for the words of its list; "the app" when it names none here */
    private static @NonNull Microcopy appOf(@NonNull Row backup) {
        Integer appId = backup.get(InstanceBackupModel.INSTANCE_ID);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        return app == null ? HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_no_app")
            : Microcopy.literal(String.valueOf((Object) app.get(InstanceModel.NAME)));
    }

    /** @return the reads of the backup's repository that hold its turn now, the oldest first */
    public static @NonNull List<BorgRuns.Reader> readersBeside(@NonNull Row backup) {
        return BorgRuns.readers(addressOf(backup));
    }

    /** @return whether a writer of the backup's repository waits for its turn now */
    public static boolean writerWaits(@NonNull Row backup) {
        return BorgRuns.waiting(addressOf(backup)) > 0;
    }

    private static @NonNull BorgAddress addressOf(@NonNull Row backup) {
        requireBorg(backup);
        return BorgStorageKind.addressOf(HohenheimStorages.readableSettings(Objects.requireNonNull(storageOf(backup))));
    }
}
