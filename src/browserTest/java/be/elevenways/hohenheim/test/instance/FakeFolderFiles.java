package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

/**
 * A fake host's shared folders as the helper's files arm reaches them: the folder's directory in the fake host's tree,
 * every file written given the mode asked and recorded in the folder's group, as the arm's setgid folder gives it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class FakeFolderFiles implements InstanceFileSupport {

    private final @NonNull FakeHostVolumes volumes;
    private final @NonNull String server;

    FakeFolderFiles(@NonNull FakeHostVolumes volumes, @NonNull String server) {
        this.volumes = volumes;
        this.server = server;
    }

    private @NonNull Path at(@NonNull String handle, @NonNull String path) {
        Path folder = this.volumes.directoryOf(this.server, handle);
        return "/".equals(path) ? folder : folder.resolve(path.substring(1));
    }

    /** @return the group the folder holds in the fake machine's ledger, null for none */
    private @Nullable Integer groupOf(@NonNull String handle) {
        return FakeHostVolumes.SHARED_GROUPS.getOrDefault(this.server, Map.of()).get(handle);
    }

    private @NonNull Entry entryOf(@NonNull String handle, @NonNull String name, @NonNull Path file)
            throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileNotFoundException(file.toString());
        }
        FilesystemNodeKind kind = Files.isSymbolicLink(file) ? FilesystemNodeKind.SYMLINK
            : Files.isDirectory(file) ? FilesystemNodeKind.DIRECTORY : FilesystemNodeKind.FILE;
        String mode = String.format("%04o", bits(Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)));
        Integer group = FakeHostVolumes.FOLDER_FILE_GROUPS.get(file.toString());
        return new Entry(name, kind, kind == FilesystemNodeKind.FILE ? Files.size(file) : 0,
            Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().getEpochSecond(), mode,
            group == null ? null : new FileOwner(0, group));
    }

    @Override
    public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path, int maxEntries)
            throws IOException {
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> children = Files.list(this.at(handle, path))) {
            for (Path child : children.toList()) {
                entries.add(this.entryOf(handle, child.getFileName().toString(), child));
            }
        }
        return entries;
    }

    @Override
    public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        return this.entryOf(handle, "/".equals(path) ? "/" : path.substring(path.lastIndexOf('/') + 1),
            this.at(handle, path));
    }

    @Override
    public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes) throws IOException {
        return Files.readAllBytes(this.at(handle, path));
    }

    @Override
    public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
            throws IOException {
        Files.copy(this.at(handle, path), out, StandardCopyOption.REPLACE_EXISTING);
        return Files.size(out);
    }

    @Override
    public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                 @NonNull StreamRead<T> reading) throws IOException {
        try (InputStream in = Files.newInputStream(this.at(handle, path))) {
            return reading.read(in);
        }
    }

    @Override
    public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                          @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        Path file = this.at(handle, path);
        Files.write(file, content);
        this.landed(handle, file, mode);
    }

    @Override
    public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        Path file = this.at(handle, path);
        Files.copy(source, file, StandardCopyOption.REPLACE_EXISTING);
        this.landed(handle, file, mode);
    }

    /** As the helper's write arm: a part beside the file, moved into place once whole. */
    @Override
    public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        Path file = this.at(handle, path);
        try (AtomicFiles.Staged part = AtomicFiles.stage(file)) {
            if (Files.copy(body, part.path(), StandardCopyOption.REPLACE_EXISTING) != size) {
                throw new IOException("The stream for '" + path + "' did not hold " + size + " bytes");
            }
            part.commit();
        }
        this.landed(handle, file, mode);
    }

    /** A written file: the mode asked, the folder's group recorded. */
    private void landed(@NonNull String handle, @NonNull Path file, @NonNull String mode) throws IOException {
        Files.setPosixFilePermissions(file, permissions(mode));
        Integer group = this.groupOf(handle);
        if (group != null) {
            FakeHostVolumes.FOLDER_FILE_GROUPS.put(file.toString(), group);
        }
    }

    @Override
    public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                        @NonNull Map<String, String> ownerLabels) throws IOException {
        Files.setPosixFilePermissions(this.at(handle, path), permissions(mode));
    }

    @Override
    public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
        Files.setLastModifiedTime(this.at(handle, path), FileTime.fromMillis(epochSeconds * 1000));
    }

    @Override
    public void makeDirectory(@NonNull String handle, @NonNull String path,
                              @NonNull Map<String, String> ownerLabels) throws IOException {
        Files.createDirectory(this.at(handle, path));
    }

    @Override
    public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        Path target = this.at(handle, to);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(to);
        }
        Files.move(this.at(handle, from), target);
    }

    @Override
    public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        try (Stream<Path> walk = Files.walk(this.at(handle, path))) {
            for (Path each : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(each);
            }
        }
    }

    @Override
    public void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                       @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress) throws IOException {
        throw new IOException("An archive is not unpacked into a shared folder here");
    }

    @Override
    public <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                          @NonNull TreeRead<T> reading) throws IOException {
        throw new IOException("A shared folder's files are not packed into an archive here");
    }

    private static @NonNull Set<PosixFilePermission> permissions(@NonNull String mode) {
        int bits = Integer.parseInt(mode, 8);
        StringBuilder text = new StringBuilder();
        for (int shift = 6; shift >= 0; shift -= 3) {
            int part = bits >> shift & 7;
            text.append((part & 4) != 0 ? 'r' : '-').append((part & 2) != 0 ? 'w' : '-')
                .append((part & 1) != 0 ? 'x' : '-');
        }
        return PosixFilePermissions.fromString(text.toString());
    }

    private static int bits(@NonNull Set<PosixFilePermission> permissions) {
        String text = PosixFilePermissions.toString(permissions);
        int bits = 0;
        for (int at = 0; at < 9; at++) {
            bits = bits << 1 | (text.charAt(at) == '-' ? 0 : 1);
        }
        return bits;
    }
}
