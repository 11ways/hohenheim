package be.elevenways.hohenheim.server.util;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.server.io.BulkInputStream;
import be.elevenways.protoblast.common.util.BlastString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * THE tar codec of the controller: a streaming ustar/PAX {@link Writer} for what the
 * controller pushes into a container, and a STRICT {@link Reader} for what comes back out.
 *
 * AIDEV-NOTE: this replaced the system {@code tar} binary on BOTH lanes, for two defects of
 * the same root. (1) Extraction: a tar a daemon hands back is authored by whatever runs in
 * the container, so an entry can be a SYMLINK to {@code /var/lib/hohenheim/hohenheim.db};
 * unpacking it with {@code tar -xf} and then reading the "extracted file" read the
 * controller's own database or TLS keys. The reader here never creates a link at all:
 * {@link #readSingleFile} accepts exactly one REGULAR entry and {@link #extractTo} accepts
 * regular files and directories only, both refusing links, devices and anything else by
 * name. (2) Creation: file names handed to {@code tar -cf} on its argv were OPTIONS when they
 * started with {@code -} (a file-manager upload named {@code --checkpoint-action=...}). Here a
 * name is only ever data inside a header.
 *
 * AIDEV-NOTE: the writer keeps GNU tar's observable shape so a container sees what it saw
 * before: symlinks are stored as links (never followed), each entry carries the host file's
 * numeric uid/gid and permission bits (the daemon applies them at extraction), a second
 * hard link to one inode is stored as a plain copy, a socket is skipped the way GNU tar
 * skips it, and a device or FIFO is refused rather than recreated inside a workload.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public final class Tar {

    /** What one archive entry is. */
    public enum Kind { FILE, DIRECTORY, SYMLINK, HARDLINK, OTHER }

    /**
     * One entry header as the reader parsed it.
     *
     * @param name     the entry name, PAX/GNU long names already applied
     * @param linkName the link target for SYMLINK/HARDLINK, else empty
     * @param mode     the permission bits (low 12 bits)
     * @param owner    the numeric uid and gid the header carries, which a daemon applies at extraction
     * @param modified the epoch seconds the header carries
     */
    public record Entry(@NonNull String name, @NonNull Kind kind, long size,
                        @NonNull String linkName, int mode, @NonNull Owner owner, long modified) {}

    private static final int BLOCK = 512;
    private static final long MAX_OCTAL_SIZE = 077777777777L;
    private static final long MAX_OCTAL_ID = 07777777L;
    private static final long MAX_OCTAL_TIME = 077777777777L;

    /** Cap on a PAX or GNU long-name body; a real one is a few hundred bytes. */
    private static final int MAX_META_BYTES = (int) ByteUnit.MEGABYTE.factor();

    /**
     * The bytes a single-file archive may carry on top of its file: the entry header, the
     * padding to a block, the two-block end marker and the PAX or GNU records a daemon adds
     * for a long name or extended attributes (a few hundred bytes each in practice).
     */
    private static final long SINGLE_FILE_ENVELOPE_BYTES = 64 * 1024;

    private static final int FILE_TYPE_MASK = 0170000;
    private static final int SOCKET_TYPE = 0140000;

    private Tar() {
    }

    // -- writer ---------------------------------------------------------------

    /** How an archived entry's owner and mode are written. */
    public enum Ownerships {

        /** As the host path has them. */
        AS_ON_DISK,

        /**
         * As git records a source tree: owned by root, a file 0644 or 0755 when its owner may execute it, a directory
         * 0755.
         *
         * AIDEV-NOTE: a checkout is written by the controller's service account under its restrictive umask, and a
         * builder that keeps the context's owner and mode on COPY (kaniko does) baked both into the image: an nginx
         * worker then could not read the index.html it served (403). Git tracks only the executable bit, so this is
         * the tree the repository describes, whoever checked it out.
         */
        SOURCE_TREE;

        private @NonNull Ownership applyTo(@NonNull Ownership disk, boolean directory) {
            return switch (this) {
                case AS_ON_DISK -> disk;
                case SOURCE_TREE -> new Ownership(directory || (disk.mode() & 0100) != 0 ? 0755 : 0644,
                    disk.fileType(), 0, 0);
            };
        }
    }

    /**
     * The numeric owner every entry of an archive is written with, whatever owns its host file: the daemon applies it
     * at extraction, so a file lands owned by whoever owns the directory it goes into, with no chown after it.
     */
    public record Owner(long uid, long gid) {

        /** @return the owner {@code stat -c '%u:%g'} printed, null for text that names none */
        public static @Nullable Owner parse(@NonNull String text) {
            String[] parts = text.trim().split(":");
            if (parts.length != 2) return null;
            try {
                long uid = Long.parseLong(parts[0]);
                long gid = Long.parseLong(parts[1]);
                return uid < 0 || gid < 0 || uid > MAX_OCTAL_ID || gid > MAX_OCTAL_ID ? null : new Owner(uid, gid);
            } catch (NumberFormatException notOwner) {
                return null;
            }
        }
    }

    /**
     * Streams an archive to an {@link OutputStream}; nothing is buffered beyond one block.
     * The caller writes the end-of-archive marker with {@link #finish()} only on success, so
     * a failed walk never produces an archive that LOOKS complete.
     */
    public static final class Writer {

        private final OutputStream out;
        private final Ownerships ownerships;
        private final @Nullable Owner owner;

        public Writer(@NonNull OutputStream out) {
            this(out, Ownerships.AS_ON_DISK);
        }

        public Writer(@NonNull OutputStream out, @NonNull Ownerships ownerships) {
            this(out, ownerships, null);
        }

        /** @param owner the owner every entry is written with, null for the one {@code ownerships} gives */
        public Writer(@NonNull OutputStream out, @NonNull Ownerships ownerships, @Nullable Owner owner) {
            this.out = out;
            this.ownerships = ownerships;
            this.owner = owner;
        }

        /** @return the entry's owner and mode as written: the ownerships' rule, then the fixed owner if one is set */
        private @NonNull Ownership written(@NonNull Path source, boolean directory) throws IOException {
            Ownership ruled = this.ownerships.applyTo(Ownership.of(source), directory);
            return this.owner == null ? ruled
                : new Ownership(ruled.mode(), ruled.fileType(), this.owner.uid(), this.owner.gid());
        }

        /**
         * Add one host path under {@code entryName}: a directory brings its whole subtree
         * (children in name order), a symlink is stored as a link and never followed.
         *
         * @throws IOException for a device or FIFO, or a file that changed size mid-read
         */
        public void add(@NonNull Path source, @NonNull String entryName) throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(source,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Ownership ownership = this.written(source, attributes.isDirectory());
            long mtime = attributes.lastModifiedTime().toMillis() / 1000;
            if (attributes.isSymbolicLink()) {
                writeEntryHeader(entryName, '2', 0, Files.readSymbolicLink(source).toString(),
                    0777, ownership, mtime);
                return;
            }
            if (attributes.isDirectory()) {
                String directoryName = entryName.endsWith("/") ? entryName : entryName + "/";
                writeEntryHeader(directoryName, '5', 0, "", ownership.mode(), ownership, mtime);
                List<Path> children;
                try (Stream<Path> listing = Files.list(source)) {
                    children = listing.sorted().toList();
                }
                for (Path child : children) {
                    add(child, directoryName + child.getFileName());
                }
                return;
            }
            if (attributes.isRegularFile()) {
                long size = attributes.size();
                writeEntryHeader(entryName, '0', size, "", ownership.mode(), ownership, mtime);
                try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                    copyExactly(in, size, source);
                }
                pad(size);
                return;
            }
            if (ownership.fileType() == SOCKET_TYPE) {
                return;   // GNU tar's own behaviour: a socket is not archivable content
            }
            throw new IOException("Refusing to archive '" + source + "': it is not a regular"
                + " file, a directory or a symlink");
        }

        /**
         * Add ONLY the directory header of {@code source} (its mode and owner), never its
         * contents -- the {@code ./} or {@code prefix/} root entry a whole-tree push carries.
         */
        public void addDirectoryHeader(@NonNull Path source, @NonNull String entryName)
                throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(source,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory()) {
                throw new IOException("'" + source + "' is not a directory");
            }
            Ownership ownership = this.written(source, true);
            String directoryName = entryName.endsWith("/") ? entryName : entryName + "/";
            writeEntryHeader(directoryName, '5', 0, "", ownership.mode(), ownership,
                attributes.lastModifiedTime().toMillis() / 1000);
        }

        /**
         * Add a regular file entry whose bytes stream from {@code body}: an entry of an archive being repacked, never
         * a host path.
         *
         * @param mode permission bits; setuid, setgid and sticky are never written
         * @throws IOException when {@code body} holds fewer than {@code size} bytes
         */
        public void addFile(@NonNull String entryName, long size, int mode, long mtime, @NonNull InputStream body)
                throws IOException {
            this.addFile(entryName, size, mode, mtime, body, null);
        }

        /**
         * {@link #addFile(String, long, int, long, InputStream)} owned by {@code owner}: one archive whose entries
         * land owned each as its own place needs.
         *
         * @param owner the entry's owner, null for the writer's fixed owner, else root
         */
        public void addFile(@NonNull String entryName, long size, int mode, long mtime, @NonNull InputStream body,
                            @Nullable Owner owner) throws IOException {
            writeEntryHeader(entryName, '0', size, "", mode & 0777, this.streamed(owner), mtime);
            copyExactly(body, size, Path.of(entryName));
            pad(size);
        }

        /** Add a directory entry of its own, never what a host directory holds. */
        public void addDirectory(@NonNull String entryName, int mode, long mtime) throws IOException {
            this.addDirectory(entryName, mode, mtime, null);
        }

        /** {@link #addDirectory(String, int, long)} owned by {@code owner}, null for the writer's fixed owner. */
        public void addDirectory(@NonNull String entryName, int mode, long mtime, @Nullable Owner owner)
                throws IOException {
            String directoryName = entryName.endsWith("/") ? entryName : entryName + "/";
            writeEntryHeader(directoryName, '5', 0, "", mode & 0777, this.streamed(owner), mtime);
        }

        /** Add a symbolic link entry naming {@code target}, which is stored as given and never followed. */
        public void addSymlink(@NonNull String entryName, @NonNull String target, long mtime) throws IOException {
            writeEntryHeader(entryName, '2', 0, target, 0777, this.streamed(null), mtime);
        }

        /** @return the owner of an entry that has no host file: its own, else the fixed owner, else root */
        private @NonNull Ownership streamed(@Nullable Owner own) {
            Owner owner = own != null ? own : this.owner;
            return owner == null ? new Ownership(0, 0, 0, 0) : new Ownership(0, 0, owner.uid(), owner.gid());
        }

        /** Write the end-of-archive marker (two zero blocks) and flush. */
        public void finish() throws IOException {
            this.out.write(new byte[BLOCK * 2]);
            this.out.flush();
        }

        private void copyExactly(InputStream in, long size, Path source) throws IOException {
            byte[] buffer = new byte[64 * 1024];
            long remaining = size;
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new IOException("'" + source + "' shrank while it was being archived");
                }
                this.out.write(buffer, 0, read);
                remaining -= read;
            }
        }

        private void pad(long size) throws IOException {
            int padding = (int) ((BLOCK - size % BLOCK) % BLOCK);
            if (padding > 0) {
                this.out.write(new byte[padding]);
            }
        }

        private void writeEntryHeader(String name, char type, long size, String linkName,
                                      int mode, Ownership ownership, long mtime)
                throws IOException {
            Map<String, String> pax = new LinkedHashMap<>();
            if (!fitsUstar(name)) {
                pax.put("path", name);
            }
            if (!fitsUstar(linkName)) {
                pax.put("linkpath", linkName);
            }
            if (size > MAX_OCTAL_SIZE) {
                pax.put("size", String.valueOf(size));
            }
            if (ownership.uid() > MAX_OCTAL_ID) {
                pax.put("uid", String.valueOf(ownership.uid()));
            }
            if (ownership.gid() > MAX_OCTAL_ID) {
                pax.put("gid", String.valueOf(ownership.gid()));
            }
            long clampedTime = Math.max(0, Math.min(mtime, MAX_OCTAL_TIME));
            if (!pax.isEmpty()) {
                byte[] records = paxRecords(pax);
                this.out.write(header("PaxHeaders/" + asciiName(name), 'x', records.length, "",
                    0644, 0, 0, clampedTime));
                this.out.write(records);
                pad(records.length);
            }
            this.out.write(header(asciiName(name), type,
                Math.min(size, MAX_OCTAL_SIZE), asciiName(linkName), mode,
                Math.min(ownership.uid(), MAX_OCTAL_ID), Math.min(ownership.gid(), MAX_OCTAL_ID),
                clampedTime));
        }
    }

    /** Whether a name is representable in a plain ustar field (ASCII, at most 100 bytes). */
    private static boolean fitsUstar(String text) {
        if (text.length() > 100) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /** The ustar field spelling of a name whose real value rides a PAX record. */
    private static String asciiName(String text) {
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < text.length() && safe.length() < 100; i++) {
            char c = text.charAt(i);
            safe.append(c >= 0x20 && c <= 0x7E ? c : '_');
        }
        return safe.toString();
    }

    /** PAX records: {@code "<len> <key>=<value>\n"} where len counts the whole record. */
    private static byte[] paxRecords(Map<String, String> values) {
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        for (Map.Entry<String, String> value : values.entrySet()) {
            byte[] body = (" " + value.getKey() + "=" + value.getValue() + "\n")
                .getBytes(StandardCharsets.UTF_8);
            int length = body.length + 1;
            while (String.valueOf(length).length() + body.length != length) {
                length = String.valueOf(length).length() + body.length;
            }
            records.writeBytes(String.valueOf(length).getBytes(StandardCharsets.US_ASCII));
            records.writeBytes(body);
        }
        return records.toByteArray();
    }

    private static byte[] header(String name, char type, long size, String linkName, int mode,
                                 long uid, long gid, long mtime) {
        byte[] block = new byte[BLOCK];
        putString(block, 0, 100, name);
        putOctal(block, 100, 8, mode & 07777);
        putOctal(block, 108, 8, uid);
        putOctal(block, 116, 8, gid);
        putOctal(block, 124, 12, size);
        putOctal(block, 136, 12, mtime);
        block[156] = (byte) type;
        putString(block, 157, 100, linkName);
        putString(block, 257, 6, "ustar");
        block[263] = '0';
        block[264] = '0';
        for (int i = 148; i < 156; i++) {
            block[i] = ' ';
        }
        long checksum = 0;
        for (byte b : block) {
            checksum += b & 0xFF;
        }
        // The checksum field is six octal digits, a NUL, then a space.
        putOctal(block, 148, 7, checksum);
        block[155] = ' ';
        return block;
    }

    private static void putString(byte[] block, int offset, int length, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, block, offset, Math.min(bytes.length, length));
    }

    private static void putOctal(byte[] block, int offset, int length, long value) {
        putString(block, offset, length - 1, BlastString.zeroPad(Long.toOctalString(value), length - 1));
        block[offset + length - 1] = 0;
    }

    /** The numeric owner and mode of a path, lstat-ed; falls back to root-owned 0644 bits. */
    private record Ownership(int mode, int fileType, long uid, long gid) {

        static Ownership of(Path path) throws IOException {
            try {
                Map<String, Object> unix = Files.readAttributes(path, "unix:mode,uid,gid",
                    LinkOption.NOFOLLOW_LINKS);
                int mode = ((Number) unix.get("mode")).intValue();
                return new Ownership(mode & 07777, mode & FILE_TYPE_MASK,
                    ((Number) unix.get("uid")).longValue(), ((Number) unix.get("gid")).longValue());
            } catch (UnsupportedOperationException | IllegalArgumentException noUnixView) {
                int mode = 0;
                try {
                    for (PosixFilePermission permission : Files.getPosixFilePermissions(path,
                            LinkOption.NOFOLLOW_LINKS)) {
                        mode |= 1 << (8 - permission.ordinal());
                    }
                } catch (UnsupportedOperationException noPosix) {
                    mode = 0644;
                }
                return new Ownership(mode, 0, 0, 0);
            }
        }
    }

    // -- reader ---------------------------------------------------------------

    /**
     * Parses an archive entry by entry. PAX ({@code x}) and GNU long-name ({@code L}/{@code K})
     * headers are folded into the entry they describe; a global PAX header is skipped. Every
     * header's checksum is verified, and an archive that ends without its zero-block marker
     * is a truncated archive, never a short one.
     *
     * AIDEV-NOTE: a GNU sparse member of a PAX archive (GNU tar's {@code --sparse}, formats 0.0, 0.1 and 1.0) is
     * read as the file it stores: its real name ({@code GNU.sparse.name}, where the header names a
     * {@code GNUSparseFile.N/...} path), its real size, and a body with its holes read back as zeros. vzdump writes
     * one whenever tar finds a hole in a file, its first member {@code ./etc/vzdump/pct.conf} included (9 of 10
     * archives of the Gobelijn move, 2026-12-16). A sparse format this reader does not know is refused by name.
     */
    public static final class Reader {

        private final InputStream in;
        private long remaining;
        private long padding;
        private @Nullable Sparse sparse;

        public Reader(@NonNull InputStream in) {
            this.in = in;
        }

        /** @return the next entry, or null at the end-of-archive marker */
        public @Nullable Entry next() throws IOException {
            skip(this.remaining + this.padding);
            this.remaining = 0;
            this.padding = 0;
            this.sparse = null;
            String longName = null;
            String longLink = null;
            Long paxSize = null;
            Pax described = null;
            while (true) {
                byte[] header = readBlock();
                if (header == null) {
                    throw new EOFException("Tar archive ended without its end-of-archive marker");
                }
                if (allZero(header)) {
                    return null;
                }
                verifyChecksum(header);
                char type = (char) (header[156] & 0xFF);
                long size = parseNumber(header, 124, 12);
                if (size < 0) {
                    throw new IOException("Tar entry declares a negative size");
                }
                switch (type) {
                    case 'x' -> {
                        described = parsePax(readMeta(size));
                        Map<String, String> pax = described.values();
                        if (pax.containsKey("path")) {
                            longName = pax.get("path");
                        }
                        if (pax.containsKey("linkpath")) {
                            longLink = pax.get("linkpath");
                        }
                        if (pax.containsKey("size")) {
                            paxSize = decimal(pax.get("size"), "Tar PAX header carries a bad size");
                        }
                        continue;
                    }
                    case 'g' -> {
                        skip(size + paddingOf(size));
                        continue;
                    }
                    case 'L' -> {
                        longName = cString(readMeta(size));
                        continue;
                    }
                    case 'K' -> {
                        longLink = cString(readMeta(size));
                        continue;
                    }
                    default -> {
                        // an entry proper, handled below
                    }
                }
                if (paxSize != null) {
                    size = paxSize;
                    if (size < 0) {
                        throw new IOException("Tar entry declares a negative size");
                    }
                }
                String name = described != null && described.values().containsKey(SPARSE_NAME)
                    ? described.values().get(SPARSE_NAME) : longName != null ? longName : ustarName(header);
                String link = longLink != null ? longLink : field(header, 157, 100);
                Kind kind = switch (type) {
                    case '0', '\0', '7' -> Kind.FILE;
                    case '1' -> Kind.HARDLINK;
                    case '2' -> Kind.SYMLINK;
                    case '5' -> Kind.DIRECTORY;
                    default -> Kind.OTHER;
                };
                this.remaining = size;
                this.padding = paddingOf(size);
                long real = size;
                if (described != null && described.sparse()) {
                    this.sparse = this.sparseOf(described, name);
                    real = this.sparse.size;
                }
                int mode = (int) (parseNumber(header, 100, 8) & 07777);
                Owner owner = new Owner(parseNumber(header, 108, 8), parseNumber(header, 116, 8));
                return new Entry(name, kind, real, link, mode, owner, parseNumber(header, 136, 12));
            }
        }

        /**
         * Reads the sparse map of the current entry: from its PAX records (formats 0.0 and 0.1) or from the start of
         * its data (1.0), which that read consumes.
         *
         * @throws IOException for a sparse format this reader does not know, or a map its stored data contradicts
         */
        private @NonNull Sparse sparseOf(@NonNull Pax described, @NonNull String name) throws IOException {
            Map<String, String> pax = described.values();
            String major = pax.get("GNU.sparse.major");
            String minor = pax.get("GNU.sparse.minor");
            List<Long> map;
            String realSize;
            if (major != null || minor != null) {
                if (!"1".equals(major) || !"0".equals(minor)) {
                    throw new IOException("Tar entry '" + name + "' is stored in GNU sparse format " + major + "."
                        + minor + ", which this reader does not know (it reads 0.0, 0.1 and 1.0)");
                }
                map = this.storedMap(name);
                realSize = pax.get("GNU.sparse.realsize");
            } else if (pax.containsKey("GNU.sparse.map")) {
                map = new ArrayList<>();
                for (String number : pax.get("GNU.sparse.map").split(",", -1)) {
                    map.add(decimal(number, malformedMap(name)));
                }
                realSize = pax.get("GNU.sparse.size");
            } else {
                map = described.oldMap();
                realSize = pax.get("GNU.sparse.size");
            }
            if (realSize == null || map.size() % 2 != 0) {
                throw new IOException(malformedMap(name));
            }
            long size = decimal(realSize, malformedMap(name));
            int count = map.size() / 2;
            long[] offsets = new long[count];
            long[] lengths = new long[count];
            long end = 0;
            long stored = 0;
            for (int i = 0; i < count; i++) {
                offsets[i] = map.get(2 * i);
                lengths[i] = map.get(2 * i + 1);
                if (offsets[i] < end || lengths[i] < 0 || lengths[i] > size - offsets[i]) {
                    throw new IOException(malformedMap(name));
                }
                end = offsets[i] + lengths[i];
                stored += lengths[i];
            }
            if (stored != this.remaining) {
                throw new IOException(malformedMap(name));
            }
            return new Sparse(offsets, lengths, size);
        }

        /**
         * Reads a format 1.0 map from the start of the entry's data: decimal numbers on lines of their own, its count
         * of regions then each region's offset and length, padded to whole blocks.
         */
        private @NonNull List<Long> storedMap(@NonNull String name) throws IOException {
            StringBuilder text = new StringBuilder();
            List<Long> numbers = new ArrayList<>();
            long wanted = -1;
            while (wanted < 0 || numbers.size() < wanted) {
                if (this.remaining < BLOCK || text.length() + BLOCK > MAX_META_BYTES) {
                    throw new IOException(malformedMap(name));
                }
                byte[] block = this.in.readNBytes(BLOCK);
                if (block.length != BLOCK) {
                    throw new EOFException("Tar archive truncated inside a sparse map");
                }
                this.remaining -= BLOCK;
                text.append(new String(block, StandardCharsets.US_ASCII));
                int line;
                while ((wanted < 0 || numbers.size() < wanted) && (line = text.indexOf("\n")) >= 0) {
                    long number = decimal(text.substring(0, line), malformedMap(name));
                    text.delete(0, line + 1);
                    if (wanted < 0) {
                        if (number > MAX_META_BYTES) {
                            throw new IOException(malformedMap(name));
                        }
                        wanted = 2 * number;
                    } else {
                        numbers.add(number);
                    }
                }
            }
            return numbers;
        }

        /** The current entry's content, a sparse entry's holes read as zeros; reading past its size answers EOF. */
        public @NonNull InputStream body() {
            Sparse holes = this.sparse;
            return new BulkInputStream() {
                @Override
                public int read(byte @NonNull [] buffer, int offset, int length)
                        throws IOException {
                    if (holes != null) {
                        return holes.read(Reader.this, buffer, offset, length);
                    }
                    if (Reader.this.remaining <= 0) {
                        return -1;
                    }
                    return Reader.this.stored(buffer, offset, (int) Math.min(length, Reader.this.remaining));
                }
            };
        }

        /** Reads up to {@code want} bytes of the current entry's stored data. */
        private int stored(byte @NonNull [] buffer, int offset, int want) throws IOException {
            int read = this.in.read(buffer, offset, want);
            if (read < 0) {
                throw new EOFException("Tar entry truncated with " + this.remaining + " bytes missing");
            }
            this.remaining -= read;
            return read;
        }

        private byte @Nullable [] readBlock() throws IOException {
            byte[] block = new byte[BLOCK];
            int filled = 0;
            while (filled < BLOCK) {
                int read = this.in.read(block, filled, BLOCK - filled);
                if (read < 0) {
                    if (filled == 0) {
                        return null;
                    }
                    throw new EOFException("Tar archive truncated inside a header block");
                }
                filled += read;
            }
            return block;
        }

        private byte[] readMeta(long size) throws IOException {
            if (size > MAX_META_BYTES) {
                throw new IOException("Tar metadata header of " + size + " bytes refused");
            }
            byte[] data = this.in.readNBytes((int) size);
            if (data.length != size) {
                throw new EOFException("Tar archive truncated inside a metadata header");
            }
            skip(paddingOf(size));
            return data;
        }

        private void skip(long count) throws IOException {
            long left = count;
            byte[] buffer = new byte[8192];
            while (left > 0) {
                int read = this.in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) {
                    throw new EOFException("Tar archive truncated inside an entry");
                }
                left -= read;
            }
        }
    }

    /** A sparse entry's regions of data, in order, and the position its body has been read to. */
    private static final class Sparse {

        private final long[] offsets;
        private final long[] lengths;
        private final long size;
        private long position;
        private int region;

        private Sparse(long @NonNull [] offsets, long @NonNull [] lengths, long size) {
            this.offsets = offsets;
            this.lengths = lengths;
            this.size = size;
        }

        /** Reads on: a region's bytes from the archive, a hole's as zeros. */
        private int read(@NonNull Reader reader, byte @NonNull [] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (this.position >= this.size) {
                return -1;
            }
            while (this.region < this.offsets.length
                    && this.position >= this.offsets[this.region] + this.lengths[this.region]) {
                this.region++;
            }
            if (this.region < this.offsets.length && this.position >= this.offsets[this.region]) {
                long left = this.offsets[this.region] + this.lengths[this.region] - this.position;
                int read = reader.stored(buffer, offset, (int) Math.min(length, left));
                this.position += read;
                return read;
            }
            long hole = (this.region < this.offsets.length ? this.offsets[this.region] : this.size) - this.position;
            int zeros = (int) Math.min(length, hole);
            Arrays.fill(buffer, offset, offset + zeros, (byte) 0);
            this.position += zeros;
            return zeros;
        }
    }

    /** The PAX record naming a sparse member's real name. */
    private static final String SPARSE_NAME = "GNU.sparse.name";

    /**
     * The records of one PAX header.
     *
     * @param values the records by key, a later one of a key winning
     * @param oldMap the {@code GNU.sparse.offset} and {@code GNU.sparse.numbytes} records of format 0.0, in order,
     *               which repeat their keys
     */
    private record Pax(@NonNull Map<String, String> values, @NonNull List<Long> oldMap) {

        /** @return whether the header describes a GNU sparse member */
        boolean sparse() {
            return this.values.keySet().stream().anyMatch(key -> key.startsWith("GNU.sparse."));
        }
    }

    private static @NonNull String malformedMap(@NonNull String name) {
        return "Tar entry '" + name + "' carries a malformed GNU sparse map";
    }

    /** @return the decimal number {@code text} holds */
    private static long decimal(@NonNull String text, @NonNull String refusal) throws IOException {
        try {
            long value = Long.parseLong(text.trim());
            if (value < 0) {
                throw new IOException(refusal);
            }
            return value;
        } catch (NumberFormatException bad) {
            throw new IOException(refusal);
        }
    }

    private static long paddingOf(long size) {
        return (BLOCK - size % BLOCK) % BLOCK;
    }

    private static boolean allZero(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static void verifyChecksum(byte[] header) throws IOException {
        long declared = parseNumber(header, 148, 8);
        long unsigned = 0;
        long signed = 0;
        for (int i = 0; i < BLOCK; i++) {
            int value = i >= 148 && i < 156 ? ' ' : header[i];
            unsigned += value & 0xFF;
            signed += (byte) value;
        }
        if (declared != unsigned && declared != signed) {
            throw new IOException("Tar header checksum mismatch: not a tar archive, or a"
                + " corrupted one");
        }
    }

    /** An octal field, or GNU base-256 when the high bit of its first byte is set. */
    private static long parseNumber(byte[] header, int offset, int length) throws IOException {
        if ((header[offset] & 0x80) != 0) {
            if ((header[offset] & 0x40) != 0) {
                throw new IOException("Tar header carries a negative base-256 number");
            }
            long value = header[offset] & 0x3F;
            for (int i = offset + 1; i < offset + length; i++) {
                if ((value >>> 55) != 0) {
                    throw new IOException("Tar header number overflows");
                }
                value = (value << 8) | (header[i] & 0xFF);
            }
            return value;
        }
        String text = field(header, offset, length).trim();
        if (text.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(text, 8);
        } catch (NumberFormatException bad) {
            throw new IOException("Tar header carries a malformed number '" + text + "'");
        }
    }

    private static String field(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static String ustarName(byte[] header) {
        String name = field(header, 0, 100);
        boolean ustar = field(header, 257, 6).startsWith("ustar");
        String prefix = ustar ? field(header, 345, 155) : "";
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private static String cString(byte[] data) {
        int end = 0;
        while (end < data.length && data[end] != 0) {
            end++;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static @NonNull Pax parsePax(byte[] data) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        List<Long> oldMap = new ArrayList<>();
        int position = 0;
        while (position < data.length) {
            int space = position;
            while (space < data.length && data[space] != ' ') {
                space++;
            }
            int length;
            try {
                length = Integer.parseInt(new String(data, position, space - position,
                    StandardCharsets.US_ASCII));
            } catch (NumberFormatException bad) {
                throw new IOException("Tar PAX header is malformed");
            }
            int end = position + length;
            if (length <= 0 || end > data.length || space >= end || data[end - 1] != '\n') {
                throw new IOException("Tar PAX header is malformed");
            }
            String record = new String(data, space + 1, end - space - 2, StandardCharsets.UTF_8);
            int equals = record.indexOf('=');
            if (equals <= 0) {
                throw new IOException("Tar PAX header is malformed");
            }
            String key = record.substring(0, equals);
            String value = record.substring(equals + 1);
            values.put(key, value);
            if ("GNU.sparse.offset".equals(key) || "GNU.sparse.numbytes".equals(key)) {
                oldMap.add(decimal(value, "Tar PAX header carries a bad GNU sparse record"));
            }
            position = end;
        }
        return new Pax(values, oldMap);
    }

    // -- the strict consumers -------------------------------------------------

    /**
     * The TRANSFER cap for a single-file archive whose FILE may be {@code fileCap} bytes.
     *
     * AIDEV-NOTE: a caller's cap names the file, but the wire carries the tar envelope too,
     * so capping the transfer at the file cap refused every file within about 2 KiB of it (a
     * 6-byte file under a 1 KiB cap arrives as a 2048-byte archive). The wire gets the
     * envelope on top and {@link #readSingleFile} still enforces the file cap exactly.
     */
    public static long transferCapForSingleFile(long fileCap) {
        return fileCap > Long.MAX_VALUE - SINGLE_FILE_ENVELOPE_BYTES
            ? Long.MAX_VALUE : fileCap + SINGLE_FILE_ENVELOPE_BYTES;
    }

    /**
     * The bytes a tar stream spends on one entry holding {@code size} bytes: its header block and its body padded to
     * a block, without the records a long name adds.
     */
    public static long entryBytes(long size) {
        return BLOCK + Math.ceilDiv(size, BLOCK) * BLOCK;
    }

    /**
     * Read an archive that must hold EXACTLY ONE regular file -- the Docker envelope of a
     * single-file {@code GET /archive} -- and return its bytes.
     *
     * @throws IOException naming the entry when it is a link, directory, device or anything
     *         else, when there is no entry or more than one, or when the archive is truncated
     * @throws Http11.BodyCapExceededException when the file exceeds {@code maxBytes}
     */
    public static byte @NonNull [] readSingleFile(@NonNull InputStream archive, long maxBytes)
            throws IOException {
        return readSingleFile(archive, maxBytes, body -> body.readAllBytes());
    }

    /**
     * {@link #readSingleFile} streamed into {@code outFile}, which is only opened after the
     * entry proved to be a regular file and is removed again on any later failure.
     *
     * @return the file's size in bytes
     */
    public static long readSingleFile(@NonNull InputStream archive, @NonNull Path outFile,
                                      long maxBytes) throws IOException {
        return StreamRead.intoFile(outFile, reading -> readSingleFile(archive, maxBytes, reading));
    }

    /**
     * {@link #readSingleFile} handed to {@code reading} as it streams, only once the entry proved to be a regular file.
     *
     * AIDEV-NOTE: the archive is proved to hold no second entry after {@code reading} returns, which reads past what
     * it left of the file; a reader stopping early on a large file therefore pays for its whole transfer.
     */
    public static <T> T readSingleFile(@NonNull InputStream archive, long maxBytes, @NonNull StreamRead<T> reading)
            throws IOException {
        Reader reader = new Reader(archive);
        requireSingleRegular(reader, maxBytes);
        T read = reading.read(reader.body());
        requireEnd(reader);
        return read;
    }

    private static Entry requireSingleRegular(Reader reader, long maxBytes) throws IOException {
        Entry entry = reader.next();
        if (entry == null) {
            throw new IOException("The archive contained no file");
        }
        if (entry.kind() != Kind.FILE) {
            throw new IOException("Refusing archive entry '" + entry.name() + "': it is a "
                + describe(entry.kind()) + ", not a regular file");
        }
        if (entry.size() > maxBytes) {
            throw new Http11.BodyCapExceededException("Archived file '" + entry.name() + "' ("
                + entry.size() + " bytes) exceeds the " + maxBytes + "-byte cap");
        }
        return entry;
    }

    /** The operator-facing word for an entry kind. */
    private static @NonNull String describe(@NonNull Kind kind) {
        return switch (kind) {
            case FILE -> "regular file";
            case DIRECTORY -> "directory";
            case SYMLINK -> "symlink";
            case HARDLINK -> "hardlink";
            case OTHER -> "device, FIFO or other special entry";
        };
    }

    private static void requireEnd(Reader reader) throws IOException {
        Entry extra = reader.next();
        if (extra != null) {
            throw new IOException("Refusing an archive that holds more than one entry ('"
                + extra.name() + "')");
        }
    }

    /**
     * Extract an archive of REGULAR FILES AND DIRECTORIES under {@code root}, and nothing
     * else.
     *
     * AIDEV-NOTE: every component on the way to an entry is LSTAT-ed and must be a real
     * directory; a pre-existing symlink anywhere under {@code root} (a tenant checkout can
     * carry one) is a refusal, never a hop. Files are created with CREATE_NEW and
     * NOFOLLOW_LINKS, so nothing is overwritten and no link is ever written through.
     *
     * @throws IOException naming the first link, device, absolute or {@code ..} entry
     */
    public static void extractTo(@NonNull InputStream archive, @NonNull Path root)
            throws IOException {
        Reader reader = new Reader(archive);
        Entry entry;
        while ((entry = reader.next()) != null) {
            List<String> segments = segmentsOf(entry.name());
            if (segments.isEmpty()) {
                continue;   // the "./" root entry itself
            }
            if (entry.kind() != Kind.FILE && entry.kind() != Kind.DIRECTORY) {
                throw new IOException("Refusing archive entry '" + entry.name() + "': it is a "
                    + describe(entry.kind()) + ", and only regular files and directories are"
                    + " extracted");
            }
            Path parent = requireDirectories(root, segments.subList(0, segments.size() - 1));
            Path target = parent.resolve(segments.get(segments.size() - 1));
            if (entry.kind() == Kind.DIRECTORY) {
                requireDirectories(root, segments);
                continue;
            }
            try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                reader.body().transferTo(out);
            }
            applyMode(target, entry.mode());
        }
    }

    /** @return the listing of a tar file ({@link #listingOf(InputStream)}) */
    public static @NonNull Listing listingOf(@NonNull Path tar) throws IOException {
        try (InputStream in = Files.newInputStream(tar)) {
            return listingOf(in);
        }
    }

    /** @return the entry's name as a listing keys it: a directory's trailing slash dropped */
    private static @NonNull String nameOf(@NonNull Entry entry) {
        return entry.name().replaceAll("/+$", "");
    }

    /**
     * A tar's entries and what each of its files holds: what a copy is proven against, as two files of one kind, size,
     * owner and mode can still hold other bytes.
     *
     * @param entries  the entries by their names, a directory's trailing slash dropped
     * @param contents the lowercase hex SHA-256 of each file entry's content, by the same names
     */
    public record Listing(@NonNull Map<String, Entry> entries, @NonNull Map<String, String> contents) {

        /**
         * Compares this listing with a copy's: entry by entry ({@link Tar#firstDifference}), then each file's content.
         *
         * @return the first entry that is missing, differs, holds other content or is extra; null when they are the same
         */
        public @Nullable Difference firstDifference(@NonNull Listing copy) {
            Difference difference = Tar.firstDifference(this.entries, copy.entries);
            if (difference != null) {
                return difference;
            }
            for (Map.Entry<String, String> each : this.contents.entrySet()) {
                if (!each.getValue().equals(copy.contents.get(each.getKey()))) {
                    Entry held = this.entries.get(each.getKey());
                    return new Difference(held.name(), Way.CONTENT, held, copy.entries.get(each.getKey()));
                }
            }
            return null;
        }
    }

    /** How a copy's entry is not what was copied: THE vocabulary a refused copy is said by. */
    public enum Way {

        /** The copy lacks the entry. */
        MISSING("copy_differs_missing"),

        /** The entry is another kind in the copy (a file, a folder, a link). */
        KIND("copy_differs_kind"),

        /** The file holds another number of bytes in the copy. */
        SIZE("copy_differs_size"),

        /** The entry belongs to another uid:gid in the copy. */
        OWNER("copy_differs_owner"),

        /** The entry has other permission bits in the copy. */
        MODE("copy_differs_mode"),

        /** The file holds other bytes at the same size. */
        CONTENT("copy_differs_content"),

        /** The copy holds an entry the original never held. */
        EXTRA("copy_differs_extra");

        private final @NonNull String key;

        Way(@NonNull String key) {
            this.key = key;
        }
    }

    /**
     * The first entry a copy does not hold as it was copied, and how.
     *
     * @param path the entry's name as the archive carries it
     * @param held the entry as it was copied, null when the copy holds one the original never did
     * @param copy the entry as the copy holds it, null when it is missing there
     */
    public record Difference(@NonNull String path, @NonNull Way way, @Nullable Entry held, @Nullable Entry copy) {

        /** @return how the copy differs, in the reader's words: the path, and the sizes, owners or modes it compares */
        public @NonNull Microcopy words() {
            Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(this.way.key).withArg("path", this.path);
            Entry was = this.held;
            Entry is = this.copy;
            if (was == null || is == null) {
                return words;
            }
            return switch (this.way) {
                case SIZE -> words.withArg("held", was.size()).withArg("copied", is.size());
                case OWNER -> words.withArg("held", was.owner().uid() + ":" + was.owner().gid())
                    .withArg("copied", is.owner().uid() + ":" + is.owner().gid());
                case MODE -> words.withArg("held", Integer.toOctalString(was.mode()))
                    .withArg("copied", Integer.toOctalString(is.mode()));
                case MISSING, KIND, CONTENT, EXTRA -> words;
            };
        }

        /** @return the difference as the server log keeps it, every compared fact of both entries */
        @Override
        public @NonNull String toString() {
            return "'" + this.path + "' " + this.way + " in the copy (" + describe(this.copy) + " instead of "
                + describe(this.held) + ")";
        }
    }

    /**
     * A copy refused because it does not hold what was copied: the refusal a move or a carry is told by, its
     * {@link Difference} said in words ({@link Difference#words}) and kept whole in its message for the log.
     */
    public static final class CopyDiffers extends IOException {

        private final @NonNull Difference difference;

        public CopyDiffers(@NonNull String copied, @NonNull Difference difference) {
            super(copied + " does not hold what was copied: " + difference);
            this.difference = difference;
        }

        /** @return the first entry the copy does not hold as it was copied */
        public @NonNull Difference difference() {
            return this.difference;
        }
    }

    /** @return the listing of a tar as it streams, each file's content hashed as it passes */
    public static @NonNull Listing listingOf(@NonNull InputStream archive) throws IOException {
        Map<String, Entry> entries = new LinkedHashMap<>();
        Map<String, String> contents = new LinkedHashMap<>();
        Reader reader = new Reader(archive);
        for (Entry entry = reader.next(); entry != null; entry = reader.next()) {
            entries.put(nameOf(entry), entry);
            if (entry.kind() == Kind.FILE) {
                contents.put(nameOf(entry), DigestAlgorithm.SHA_256.hex(reader.body()));
            }
        }
        return new Listing(entries, contents);
    }

    /**
     * Compares two listings of one folder entry by entry (kind, size, owner, mode), and that nothing is beside them.
     *
     * @return the first entry that is missing, differs or is extra; null when they are the same
     */
    public static @Nullable Difference firstDifference(@NonNull Map<String, Entry> held,
                                                       @NonNull Map<String, Entry> landed) {
        for (Map.Entry<String, Entry> each : held.entrySet()) {
            Entry entry = each.getValue();
            Entry copy = landed.get(each.getKey());
            Way way = copy == null ? Way.MISSING : copy.kind() != entry.kind() ? Way.KIND
                : copy.size() != entry.size() ? Way.SIZE : !copy.owner().equals(entry.owner()) ? Way.OWNER
                : copy.mode() != entry.mode() ? Way.MODE : null;
            if (way != null) {
                return new Difference(entry.name(), way, entry, copy);
            }
        }
        for (Map.Entry<String, Entry> each : landed.entrySet()) {
            if (!held.containsKey(each.getKey())) {
                return new Difference(each.getValue().name(), Way.EXTRA, null, each.getValue());
            }
        }
        return null;
    }

    /** @return the bytes the files of a listing hold */
    public static long fileBytes(@NonNull Map<String, Entry> entries) {
        long bytes = 0;
        for (Entry entry : entries.values()) {
            bytes += entry.kind() == Kind.FILE ? entry.size() : 0;
        }
        return bytes;
    }

    private static @NonNull String describe(@Nullable Entry entry) {
        return entry == null ? "nothing" : entry.kind() + " " + entry.size() + " bytes, " + entry.owner().uid() + ":"
            + entry.owner().gid() + " mode " + Integer.toOctalString(entry.mode());
    }

    /**
     * An archive passed on byte for byte as it is read, its entries listed and its files hashed as they pass: what a copy
     * streamed from one daemon call into another counts and proves without holding a second copy.
     *
     * AIDEV-NOTE: it is read by the consumer (the upload) alone, which pulls each entry's header and body through a
     * strict {@link Reader}; an archive cut short fails that read, so the upload never ends as if it were whole, and
     * {@link #whole} says whether the end-of-archive marker passed.
     */
    public static final class Passing extends InputStream {

        private final InputStream source;
        private final Reader reader;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final Map<String, Entry> entries = new LinkedHashMap<>();
        private final Map<String, String> contents = new LinkedHashMap<>();
        private byte @NonNull [] buffered = new byte[0];
        private int position;
        private @Nullable InputStream body;
        private @Nullable MessageDigest digest;
        private @Nullable String hashing;
        private boolean ended;

        public Passing(@NonNull InputStream source) {
            this.source = source;
            this.reader = new Reader(new InputStream() {
                @Override
                public int read() throws IOException {
                    int value = source.read();
                    if (value >= 0) {
                        Passing.this.pending.write(value);
                    }
                    return value;
                }

                @Override
                public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                    int read = source.read(buffer, offset, length);
                    if (read > 0) {
                        Passing.this.pending.write(buffer, offset, read);
                    }
                    return read;
                }
            });
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return this.read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            while (this.position >= this.buffered.length) {
                if (this.ended) {
                    // What follows the marker (its second zero block, the record's padding) passes as it is.
                    return this.source.read(buffer, offset, length);
                }
                this.advance();
                this.buffered = this.pending.toByteArray();
                this.pending.reset();
                this.position = 0;
            }
            int count = Math.min(length, this.buffered.length - this.position);
            System.arraycopy(this.buffered, this.position, buffer, offset, count);
            this.position += count;
            return count;
        }

        /** Reads the next piece through the reader: a part of the current body, else the next header. */
        private void advance() throws IOException {
            if (this.body != null) {
                byte[] chunk = new byte[64 * 1024];
                int read = this.body.read(chunk, 0, chunk.length);
                if (read >= 0) {
                    if (this.digest != null) {
                        this.digest.update(chunk, 0, read);
                    }
                    return;
                }
                if (this.digest != null && this.hashing != null) {
                    this.contents.put(this.hashing, HexFormat.of().formatHex(this.digest.digest()));
                }
                this.digest = null;
                this.hashing = null;
                this.body = null;
            }
            Entry entry = this.reader.next();
            if (entry == null) {
                this.ended = true;
                return;
            }
            this.entries.put(nameOf(entry), entry);
            this.body = this.reader.body();
            if (entry.kind() == Kind.FILE) {
                this.digest = DigestAlgorithm.SHA_256.digest();
                this.hashing = nameOf(entry);
            }
        }

        /** @return whether the archive's end-of-archive marker passed: nothing of it was cut off */
        public boolean whole() {
            return this.ended;
        }

        /** @return the entries that passed so far, by their names, a directory's trailing slash dropped */
        public @NonNull Map<String, Entry> entries() {
            return this.entries;
        }

        /** @return the entries and file contents that passed so far ({@link Listing}) */
        public @NonNull Listing listing() {
            return new Listing(Map.copyOf(this.entries), Map.copyOf(this.contents));
        }
    }

    /**
     * Validated relative segments; "." segments dropped, anything escaping refused.
     *
     * @throws IOException for an absolute name, a NUL or a {@code ..} segment
     */
    public static @NonNull List<String> segmentsOf(@NonNull String name) throws IOException {
        if (name.startsWith("/")) {
            throw new IOException("Refusing absolute archive entry '" + name + "'");
        }
        List<String> segments = new ArrayList<>();
        for (String segment : name.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment) || segment.indexOf('\0') >= 0) {
                throw new IOException("Refusing archive entry '" + name + "': it escapes the"
                    + " extraction root");
            }
            segments.add(segment);
        }
        return segments;
    }

    /** Walk (creating as needed) a chain of REAL directories under root; never a link. */
    private static Path requireDirectories(Path root, List<String> segments) throws IOException {
        Path current = root;
        for (String segment : segments) {
            current = current.resolve(segment);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to extract through '" + current
                        + "': it exists and is not a real directory");
                }
            } else {
                Files.createDirectory(current);
            }
        }
        return current;
    }

    private static void applyMode(Path file, int mode) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PermissionBits.posix(mode));
        } catch (UnsupportedOperationException notPosix) {
            // the file keeps the default mode on a non-POSIX filesystem
        }
    }
}
