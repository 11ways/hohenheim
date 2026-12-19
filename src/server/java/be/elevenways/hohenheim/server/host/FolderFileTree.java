package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A shared folder's files on its server as the file manager's tree, every verb one call of the helper's
 * {@link PrivilegedHelper.Verb#VOLUME_FILES} arm; the handle is the folder's place on the server, the paths the tree's
 * own ("/" the folder itself).
 *
 * AIDEV-NOTE: no container stands between the bytes and the folder, unlike an app's files: the arm runs each verb as
 * the helper's files account in the folder's group (and a pool's inner groups) alone, so what lands is the folder's
 * group and what is reached is what that group may, on a Docker server and an Incus one alike (a short-lived files
 * container of the design would need a Docker daemon an Incus server has none of). A payload travels on the shell's
 * stdin and stdout, spooled by the caller: SFTP already spools whole files.
 *
 * AIDEV-NOTE: an archive is neither packed from nor unpacked into a shared folder here (the file manager's extract
 * and pack): no surface offers them on a folder, and the arm has no verb for them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class FolderFileTree implements InstanceFileSupport {

    /** The arm's exit when nothing is at the path (or on the way to it). */
    private static final int ABSENT = 3;

    /** The arm's exit when a rename finds something at its target. */
    private static final int TAKEN = 4;

    /** The sized write's exit when the folder's filesystem has less room free than the file needs (since 65). */
    private static final int NO_ROOM = 5;

    /** The sized write's exit when its part did not hold the size given; the part is removed (since 65). */
    private static final int CUT_SHORT = 6;

    /** How the sized write says the number its exit is about: {@code room <bytes>} or {@code landed <bytes>}. */
    private static final Pattern SAID_NUMBER = Pattern.compile("(?:room|landed) (\\d{1,18})");

    private final @NonNull HostShell shell;
    private final int helperMinimum;

    FolderFileTree(@NonNull HostShell shell, int helperMinimum) {
        this.shell = shell;
        this.helperMinimum = Math.max(helperMinimum, PrivilegedHelper.Verb.VOLUME_FILES.since());
    }

    @Override
    public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path, int maxEntries)
            throws IOException {
        HostShell.Result listed = this.call(handle, "list", path, String.valueOf(maxEntries));
        List<Entry> entries = parse(listed.text());
        if (entries.size() > maxEntries) {
            throw new IOException("The folder holds more than " + maxEntries + " entries");
        }
        return entries;
    }

    @Override
    public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        List<Entry> entries = parse(this.call(handle, "stat", path).text());
        if (entries.size() != 1) {
            throw new IOException("The server answered no entry for '" + path + "'");
        }
        Entry entry = entries.get(0);
        String name = "/".equals(path) ? "/" : path.substring(path.lastIndexOf('/') + 1);
        return new Entry(name, entry.kind(), entry.size(), entry.modified(), entry.mode(), entry.owner());
    }

    @Override
    public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes) throws IOException {
        Path spool = Files.createTempFile("hohenheim-folder-read", ".part");
        try {
            this.readFileTo(handle, path, spool, maxBytes);
            return Files.readAllBytes(spool);
        } finally {
            Files.deleteIfExists(spool);
        }
    }

    @Override
    public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
            throws IOException {
        HostShell.Result read;
        try (OutputStream sink = Files.newOutputStream(out)) {
            read = this.shell.runReading(this.script(handle, "read", path), sink, maxBytes,
                HostShell.PAYLOAD_TIMEOUT_SECONDS);
        }
        if (!read.ok()) {
            Files.deleteIfExists(out);
            throw this.failed(read, path);
        }
        return Files.size(out);
    }

    /** Spooled first: the shell hands a payload to a file, never to a reader. */
    @Override
    public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                 @NonNull StreamRead<T> reading) throws IOException {
        Path spool = Files.createTempFile("hohenheim-folder-read", ".part");
        try {
            this.readFileTo(handle, path, spool, maxBytes);
            try (InputStream in = Files.newInputStream(spool)) {
                return reading.read(in);
            }
        } finally {
            Files.deleteIfExists(spool);
        }
    }

    @Override
    public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                          @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        Path spool = Files.createTempFile("hohenheim-folder-write", ".part");
        try {
            Files.write(spool, content);
            this.writeFileFrom(handle, path, spool, mode, ownerLabels);
        } finally {
            Files.deleteIfExists(spool);
        }
    }

    @Override
    public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        HostShell.Result written = this.shell.runFeeding(this.script(handle, "write", path, mode), source,
            HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (!written.ok()) {
            throw this.failed(written, path);
        }
    }

    /**
     * The helper's write arm given the size (since 65): it reads the room free in the folder's filesystem before the
     * first byte, lands a part beside the target and moves it into place only when the part holds exactly the size.
     */
    @Override
    public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        String[] args = {handle, "write", path, mode, String.valueOf(size)};
        HostShell.Result written = this.shell.runFeeding(PrivilegedHelper.throughHelper(this.shell,
            Math.max(this.helperMinimum, PrivilegedHelper.FILES_WRITE_SIZED), PrivilegedHelper.Verb.VOLUME_FILES,
            args), body, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        if (written.ok()) {
            return;
        }
        Matcher said = SAID_NUMBER.matcher(written.text());
        long number = said.find() ? Long.parseLong(said.group(1)) : 0;
        throw switch (written.exitCode()) {
            case NO_ROOM -> new InstanceFileSupport.NoRoom(path, number, size);
            case CUT_SHORT -> new InstanceFileSupport.CutShort(path, number, size);
            default -> this.failed(written, path);
        };
    }

    @Override
    public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                        @NonNull Map<String, String> ownerLabels) throws IOException {
        this.call(handle, "mode", path, mode);
    }

    @Override
    public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
        this.call(handle, "time", path, String.valueOf(epochSeconds));
    }

    @Override
    public void makeDirectory(@NonNull String handle, @NonNull String path,
                              @NonNull Map<String, String> ownerLabels) throws IOException {
        this.call(handle, "mkdir", path);
    }

    @Override
    public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        this.call(handle, "rename", from, to);
    }

    @Override
    public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        if (recursive) {
            this.call(handle, "delete", path, "recursive");
        } else {
            this.call(handle, "delete", path);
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

    /** @return the arm's answer to one verb that carries no payload */
    private HostShell.@NonNull Result call(@NonNull String handle, @NonNull String action, @NonNull String... args)
            throws IOException {
        HostShell.Result result = this.shell.run(this.script(handle, action, args), HostShell.TIMEOUT_SECONDS);
        if (!result.ok()) {
            throw this.failed(result, args.length == 0 ? handle : args[0]);
        }
        return result;
    }

    private @NonNull String script(@NonNull String handle, @NonNull String action, @NonNull String... args) {
        String[] all = new String[args.length + 2];
        all[0] = handle;
        all[1] = action;
        System.arraycopy(args, 0, all, 2, args.length);
        return PrivilegedHelper.throughHelper(this.shell, this.helperMinimum, PrivilegedHelper.Verb.VOLUME_FILES, all);
    }

    /** @return the I/O failure the file manager words: nothing there, something there already, else the arm's words */
    private @NonNull IOException failed(HostShell.@NonNull Result result, @NonNull String path) {
        return switch (result.exitCode()) {
            case ABSENT -> new FileNotFoundException(path);
            case TAKEN -> new FileAlreadyExistsException(path);
            default -> new IOException(PrivilegedHelper.saidBy(result.text()));
        };
    }

    /**
     * The entries of the arm's NUL-ended lines {@code <type> <size> <seconds> <mode> <owner> <group> <name>}; a name
     * may hold spaces, never a NUL.
     */
    static @NonNull List<Entry> parse(@NonNull String text) throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (String line : text.split("\0")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split(" ", 7);
            if (parts.length != 7) {
                throw new IOException("The server answered an entry the file manager cannot read: " + line);
            }
            try {
                FilesystemNodeKind kind = switch (parts[0]) {
                    case "f" -> FilesystemNodeKind.FILE;
                    case "d" -> FilesystemNodeKind.DIRECTORY;
                    case "l" -> FilesystemNodeKind.SYMLINK;
                    default -> FilesystemNodeKind.OTHER;
                };
                String seconds = parts[2].contains(".") ? parts[2].substring(0, parts[2].indexOf('.')) : parts[2];
                int bits = Integer.parseInt(parts[3], 8) & 0777;
                FileOwner owner = new FileOwner(Integer.parseInt(parts[4]), Integer.parseInt(parts[5]));
                entries.add(new Entry(parts[6], kind, Long.parseLong(parts[1]), Long.parseLong(seconds),
                    String.format("%04o", bits), owner));
            } catch (NumberFormatException unreadable) {
                throw new IOException("The server answered an entry the file manager cannot read: " + line,
                    unreadable);
            }
        }
        return entries;
    }
}
