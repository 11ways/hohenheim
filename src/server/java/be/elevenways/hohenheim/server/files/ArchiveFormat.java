package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.server.io.BoundedZip;
import be.elevenways.protoblast.server.io.UnpackBudget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * THE archive formats the file manager unpacks and packs: the ones the controller reads and writes itself, so no app
 * image needs {@code tar}, {@code unzip} or a compressor of its own.
 *
 * AIDEV-NOTE: an archive is told by its first bytes, never by its name, when it is unpacked; a packed one by the name
 * it is given. zstd, xz and bzip2 are refused by name: the JDK reads none of them and no library for them is a
 * dependency, so an archive of one is repacked as one of these first.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum ArchiveFormat {

    TAR(List.of(".tar")),
    TAR_GZIP(List.of(".tar.gz", ".tgz")),
    ZIP(List.of(".zip"));

    /** The most bytes a zip entry that is a link may hold: its target. */
    private static final int MAX_LINK_BYTES = 4096;

    private final @NonNull List<String> extensions;

    ArchiveFormat(@NonNull List<String> extensions) {
        this.extensions = extensions;
    }

    /** @return the endings a file of this format is named with, the usual one first */
    public @NonNull List<String> extensions() {
        return this.extensions;
    }

    /** @return the format a file name ends in, null for a name of none */
    public static @Nullable ArchiveFormat named(@NonNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (ArchiveFormat format : values()) {
            for (String extension : format.extensions) {
                if (lower.endsWith(extension) && lower.length() > extension.length()) {
                    return format;
                }
            }
        }
        return null;
    }

    /** @return the format the file's first bytes are, null for a file that is none of them */
    public static @Nullable ArchiveFormat of(@NonNull Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return of(in.readNBytes(HEAD_BYTES));
        }
    }

    /** How many first bytes {@link #of(byte[])} needs to tell every format apart. */
    static final int HEAD_BYTES = 512;

    /** @return the format these first bytes of a file are ({@link #HEAD_BYTES} of them), null for none */
    static @Nullable ArchiveFormat of(byte @NonNull [] head) {
        if (head.length >= 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B) {
            return TAR_GZIP;
        }
        if (head.length >= 4 && head[0] == 'P' && head[1] == 'K' && (head[2] == 3 || head[2] == 5)
                && (head[3] == 4 || head[3] == 6)) {
            return ZIP;
        }
        if (head.length == HEAD_BYTES && "ustar".equals(new String(head, 257, 5, StandardCharsets.US_ASCII))) {
            return TAR;
        }
        return null;
    }

    /**
     * @return whether an archive of this format is read from a file only: a zip's entries are named by its central
     *         directory at its end, so it is never read as it streams
     */
    boolean readsFromFileOnly() {
        return this == ZIP;
    }

    /**
     * The archive's entries, one pass; a zip is read under {@code limits} as it inflates, a tar's entries are as long
     * as their headers say, which reading them proves.
     */
    ArchiveTree.@NonNull Reader read(@NonNull Path file, BoundedZip.@NonNull Limits limits) throws IOException {
        return this.readsFromFileOnly() ? zipEntries(BoundedZip.open(file, limits))
            : this.read(Files.newInputStream(file), limits);
    }

    /**
     * {@link #read} of a tar or a gzipped tar as it streams, the stream closed with the reader.
     *
     * @throws IllegalStateException for a format {@link #readsFromFileOnly}
     */
    ArchiveTree.@NonNull Reader read(@NonNull InputStream in, BoundedZip.@NonNull Limits limits) throws IOException {
        return switch (this) {
            case TAR -> ArchiveTree.ofTar(bounded(new BufferedInputStream(in), limits));
            case TAR_GZIP -> ArchiveTree.ofTar(bounded(new BufferedInputStream(new GZIPInputStream(in, 64 * 1024)),
                limits));
            case ZIP -> throw new IllegalStateException("A zip is read from a file, never as it streams");
        };
    }

    /**
     * A tar stream counted as it is read, whatever its headers say: the files' bytes, and a header of its own (a PAX
     * record, a link's body, a global header) at most 1 KiB an entry beyond them, so a gzip of headers inflating to
     * terabytes stops at the limit too.
     */
    private static @NonNull InputStream bounded(@NonNull InputStream in, BoundedZip.@NonNull Limits limits) {
        long allowed = limits.maxUnpackedBytes() + (limits.maxEntries() + 1L) * 1024;
        return new UnpackBudget(allowed, cap -> {
            throw new BoundedZip.LimitException(BoundedZip.Limit.UNPACKED_BYTES, cap, "The tar unpacks to more than "
                + cap + " bytes");
        }).count(in);
    }

    /**
     * A zip's file entries in central directory order: a folder is told by the files it holds, a link by its unix
     * mode, its target being what it holds.
     */
    private static ArchiveTree.@NonNull Reader zipEntries(@NonNull BoundedZip zip) {
        List<String> names = zip.names();
        return new ArchiveTree.Reader() {
            private int at = -1;

            @Override
            public ArchiveTree.@Nullable Entry next() throws IOException {
                this.at++;
                if (this.at >= names.size()) {
                    return null;
                }
                String name = names.get(this.at);
                int mode = zip.unixMode(name);
                if ((mode & 0170000) == 0120000) {
                    String target = new String(zip.read(name, MAX_LINK_BYTES), StandardCharsets.UTF_8);
                    return new ArchiveTree.Entry(name, Tar.Kind.SYMLINK, 0, 0777, 0, target);
                }
                return new ArchiveTree.Entry(name, Tar.Kind.FILE, zip.declaredSize(name),
                    (mode & 07777) == 0 ? 0644 : mode & 07777, 0, "");
            }

            @Override
            public @NonNull InputStream body() {
                try {
                    return zip.open(names.get(this.at));
                } catch (IOException unreadable) {
                    throw new UncheckedIOException(unreadable);
                }
            }

            @Override
            public void close() throws IOException {
                zip.close();
            }
        };
    }

    /** Writes the entries of one packed archive; {@link #finish} only once every entry is in. */
    interface Writer {

        /** @return whether the entry is kept; a zip keeps no link */
        boolean add(ArchiveTree.@NonNull Entry entry, @Nullable InputStream body) throws IOException;

        void finish() throws IOException;
    }

    /** @return a writer of this format onto {@code out}, every entry owned by root in a tar */
    @NonNull Writer writer(@NonNull OutputStream out) throws IOException {
        return switch (this) {
            case TAR -> tarWriter(out, out);
            case TAR_GZIP -> {
                GZIPOutputStream gzip = new GZIPOutputStream(out, 64 * 1024);
                yield tarWriter(gzip, gzip);
            }
            case ZIP -> zipWriter(new ZipOutputStream(out));
        };
    }

    private static @NonNull Writer tarWriter(@NonNull OutputStream out, @NonNull OutputStream closing) {
        Tar.Writer tar = new Tar.Writer(out);
        return new Writer() {
            @Override
            public boolean add(ArchiveTree.@NonNull Entry entry, @Nullable InputStream body) throws IOException {
                switch (entry.kind()) {
                    case DIRECTORY -> tar.addDirectory(entry.path(), entry.mode(), entry.modified());
                    case SYMLINK -> tar.addSymlink(entry.path(), entry.linkTarget(), entry.modified());
                    case FILE -> tar.addFile(entry.path(), entry.size(), entry.mode(), entry.modified(),
                        Objects.requireNonNull(body, "a file entry has its bytes"));
                    case HARDLINK, OTHER -> {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public void finish() throws IOException {
                tar.finish();
                closing.close();
            }
        };
    }

    private static @NonNull Writer zipWriter(@NonNull ZipOutputStream zip) {
        return new Writer() {
            @Override
            public boolean add(ArchiveTree.@NonNull Entry entry, @Nullable InputStream body) throws IOException {
                switch (entry.kind()) {
                    case DIRECTORY -> {
                        zip.putNextEntry(new ZipEntry(entry.path().endsWith("/") ? entry.path() : entry.path() + "/"));
                        zip.closeEntry();
                    }
                    case FILE -> {
                        ZipEntry file = new ZipEntry(entry.path());
                        if (entry.modified() > 0) {
                            file.setTime(entry.modified() * 1000);
                        }
                        zip.putNextEntry(file);
                        Objects.requireNonNull(body, "a file entry has its bytes").transferTo(zip);
                        zip.closeEntry();
                    }
                    case SYMLINK, HARDLINK, OTHER -> {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public void finish() throws IOException {
                zip.close();
            }
        };
    }
}
