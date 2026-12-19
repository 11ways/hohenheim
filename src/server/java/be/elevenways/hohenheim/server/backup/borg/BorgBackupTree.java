package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongConsumer;

/**
 * A Borg backup as the file manager's read-only tree (design 7.5): names, sizes and times from its read list
 * ({@link BorgLists}), bytes from the repository as they are asked, each a reader in the repository's turn.
 *
 * AIDEV-NOTE: every writing verb throws: {@code FileRoot.Backup} never permits WRITE, so the service refuses before one
 * is reached. A file is read by {@code borg extract --stdout}, a directory by {@code borg export-tar} as plain tar
 * (ruling B4), both streamed with nothing staged; the file's size from the list is what its read must count, so a read
 * cut short is never taken for the file.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgBackupTree implements InstanceFileSupport {

    private static final int PIPE_BYTES = 64 * 1024;

    private static final JobRunner READS = JobRunner.createProcessGlobal("borg-file-read");

    private final @NonNull Row backup;
    private final BorgLists.@NonNull Listed listed;
    private final @Nullable String guest;

    private BorgBackupTree(@NonNull Row backup, BorgLists.@NonNull Listed listed, @Nullable String guest) {
        this.backup = backup;
        this.listed = listed;
        this.guest = guest;
    }

    /** Where an archive holds a guest held whole: its own folder, a container's {@code rootfs} below it. */
    private static final String GUEST = "/guest";

    /** Where an archive holds a guest's data disks, one folder each. */
    private static final String DISKS = "/disks";

    /**
     * Where an archive of a container's Docker volumes holds each of them, by its position in the manifest; its helper
     * binds them there.
     */
    public static final String VOLUMES = "/volumes";

    /** A system container's own folder in its archive: its root, Incus's definition of it and its templates. */
    private static final Set<String> CONTAINER_FOLDER = Set.of("rootfs", "backup.yaml", "metadata.yaml", "templates");

    /** The most data disk folders browsing starts at, as many as a guest's manifest may name. */
    private static final int MOST_DISKS = 64;

    /**
     * What an archive holds as a guest held whole, judged from its own list and its row's claim together.
     *
     * AIDEV-NOTE: a found archive's claim is its manifest's, untrusted input, and its list is the archive's own; either
     * naming a guest makes it one, and only a claim of a container its folder bears out (its root a directory, nothing
     * a container's folder does not hold, no more data disk folders than a manifest may name) is browsed as one.
     * Everything else that holds or claims a guest, a machine or a kind no one names, is judged by the machine's
     * rules, which read nothing of it: unknown fails closed. A folder is counted before it is listed, so one holding
     * more than it may is judged too, never an error.
     *
     * @return null for an archive of an app's folders, {@code GuestEntry.TYPE_CONTAINER} or {@code TYPE_MACHINE}
     */
    public static @Nullable String guestOf(@NonNull Row backup, BorgLists.@NonNull Listed listed) throws IOException {
        BorgLists.Item folder = listed.stat(GUEST);
        if (folder == null && !claimsGuest(backup)) {
            return null;
        }
        BorgLists.Item root = listed.stat(GUEST + "/rootfs");
        if (BackupManifest.GuestEntry.TYPE_CONTAINER.equals(claimOf(backup)) && folder != null
                && folder.kind() == FilesystemNodeKind.DIRECTORY && root != null
                && root.kind() == FilesystemNodeKind.DIRECTORY
                && listed.childrenOf(GUEST) <= CONTAINER_FOLDER.size() && listed.childrenOf(DISKS) <= MOST_DISKS
                && listed.list(GUEST, CONTAINER_FOLDER.size()).stream()
                    .allMatch(item -> CONTAINER_FOLDER.contains(item.name()))) {
            return BackupManifest.GuestEntry.TYPE_CONTAINER;
        }
        return BackupManifest.GuestEntry.TYPE_MACHINE;
    }

    /** @return whether a backup's row claims a guest held whole: a kind of guest named, or a guest's payload */
    public static boolean claimsGuest(@NonNull Row backup) {
        return claimOf(backup) != null || BackupManifest.PAYLOAD_BORG_GUEST.equals(
            RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY)).get(BackupManifest.PAYLOAD_KEY));
    }

    /**
     * The kind of guest a backup's row establishes before its list is read, by who wrote the row: one this Hohenheim
     * made names the kind its own capture judged when it made it; a found one's claim is its manifest's, untrusted,
     * so only a claimed machine is established, as every other claim is borne out or overturned by the list
     * ({@link #guestOf}).
     *
     * @return {@code GuestEntry.TYPE_CONTAINER} or {@code TYPE_MACHINE}, null for any other row or kind
     */
    public static @Nullable String establishedGuest(@NonNull Row backup) {
        Object claim = claimOf(backup);
        if (BackupManifest.GuestEntry.TYPE_MACHINE.equals(claim)) {
            return BackupManifest.GuestEntry.TYPE_MACHINE;
        }
        return BackupManifest.GuestEntry.TYPE_CONTAINER.equals(claim) && !Boolean.TRUE.equals(RawValues.map(
            (Object) backup.get(InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_FOUND))
            ? BackupManifest.GuestEntry.TYPE_CONTAINER : null;
    }

    /** @return the kind of guest a backup's row names, untrusted for a found one; null for none */
    private static @Nullable Object claimOf(@NonNull Row backup) {
        return RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_GUEST);
    }

    /**
     * @return whether a path of a machine's archive is one of its disks: a data disk's folder, or an image of its own;
     *         never a firmware variables or TPM state file its row names, whatever it is called
     */
    public static boolean isMachineDisk(@NonNull Row backup, @NonNull String path) {
        if (RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_GUEST_STATE) instanceof List<?> state) {
            for (Object file : state) {
                String named = GUEST + "/" + file;
                if (named.equals(path) || named.startsWith(path + "/") || path.startsWith(named + "/")) {
                    return false;
                }
            }
        }
        return path.equals(DISKS) || path.startsWith(DISKS + "/") || path.startsWith(GUEST + "/")
            && path.endsWith(".img") && path.indexOf('/', GUEST.length() + 1) < 0;
    }

    /** @return why a machine's archive reads nothing of a path: its disks', or its keys' for everything else */
    public static @NonNull Microcopy machineRefusal(@NonNull Row backup, @NonNull String path) {
        return HohenheimMicrocopy.VIOLATIONS.of(isMachineDisk(backup, path) ? "borg_files_machine_disk"
            : "borg_files_machine_keys").withArg("path", path);
    }

    /** @return what the archive holds as a guest ({@link #guestOf}), null for an app's folders */
    public @Nullable String guest() {
        return this.guest;
    }

    /**
     * @return where browsing starts: a system container's root or a machine's folder, then each data disk's folder,
     *         or the disks' own folder when it holds more than a manifest may name; an app's folders as its list names
     *         them, then each Docker volume's folder ({@code /volumes/<position>}) of an archive of its volumes
     */
    public @NonNull List<String> roots() throws IOException {
        if (this.guest == null) {
            if (!BackupManifest.PAYLOAD_BORG_VOLUMES.equals(RawValues.map((Object) this.backup.get(
                    InstanceBackupModel.SUMMARY)).get(BackupManifest.PAYLOAD_KEY)) || this.listed.stat(VOLUMES) == null) {
                return this.listed.roots();
            }
            List<String> roots = new ArrayList<>(this.listed.stat("/data") != null ? this.listed.roots() : List.of());
            for (BorgLists.Item volume : this.listed.list(VOLUMES, MOST_DISKS)) {
                if (volume.kind() == FilesystemNodeKind.DIRECTORY) {
                    roots.add(volume.path());
                }
            }
            return roots;
        }
        List<String> roots = new ArrayList<>();
        roots.add(BackupManifest.GuestEntry.TYPE_CONTAINER.equals(this.guest) ? GUEST + "/rootfs" : GUEST);
        if (this.listed.stat(DISKS) != null && this.listed.childrenOf(DISKS) > MOST_DISKS) {
            roots.add(DISKS);
        } else if (this.listed.stat(DISKS) != null) {
            for (BorgLists.Item disk : this.listed.list(DISKS, MOST_DISKS)) {
                if (disk.kind() == FilesystemNodeKind.DIRECTORY) {
                    roots.add(disk.path());
                }
            }
        }
        return roots;
    }

    /** Refuses every read of a machine's archive in words, before Borg is asked anything. */
    private void requireReadable(@NonNull String path) {
        if (this.guest != null && !BackupManifest.GuestEntry.TYPE_CONTAINER.equals(this.guest)) {
            throw Violations.ofForm(machineRefusal(this.backup, path));
        }
    }

    /**
     * @return the backup's tree over its read list
     * @throws IOException {@link BorgLists.BeingRead} while its list is read, {@link BorgLists.NotRead} when that failed
     */
    public static @NonNull BorgBackupTree of(@NonNull Row backup) throws IOException {
        BorgLists.Listed listed = BorgLists.open(backup);
        return new BorgBackupTree(backup, listed, guestOf(backup, listed));
    }

    /** @return its list */
    public BorgLists.@NonNull Listed listed() {
        return this.listed;
    }

    /** @return the handle its verbs take: the backup's id */
    public @NonNull String handle() {
        return String.valueOf((Object) this.backup.get(InstanceBackupModel.ID));
    }

    @Override
    public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path, int maxEntries)
            throws IOException {
        BorgLists.Item item = this.listed.stat(path);
        if (item == null) {
            throw new FileNotFoundException(path);
        }
        List<Entry> entries = new ArrayList<>();
        for (BorgLists.Item child : this.listed.list(path, maxEntries)) {
            entries.add(entryOf(child));
        }
        return entries;
    }

    @Override
    public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        BorgLists.Item item = this.listed.stat(path);
        if (item == null) {
            throw new FileNotFoundException(path);
        }
        return entryOf(item);
    }

    private static @NonNull Entry entryOf(BorgLists.@NonNull Item item) {
        return new Entry(item.name(), item.kind(), item.size(), item.modified(), item.mode());
    }

    @Override
    public @Nullable Long contentBytes(@NonNull String handle, @NonNull String directory) {
        return this.listed.bytesBelow(directory);
    }

    @Override
    public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        this.readFileInto(handle, path, maxBytes, out);
        return out.toByteArray();
    }

    @Override
    public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
            throws IOException {
        boolean whole = false;
        try (OutputStream file = Files.newOutputStream(out)) {
            long written = this.readFileInto(handle, path, maxBytes, file);
            whole = true;
            return written;
        } finally {
            if (!whole) {
                Files.deleteIfExists(out);
            }
        }
    }

    @Override
    public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                 @NonNull StreamRead<T> reading) throws IOException {
        PipedInputStream in = new PipedInputStream(PIPE_BYTES);
        this.requireReadable(path);
        PipedOutputStream out = new PipedOutputStream(in);
        CompletableFuture<Long> extract = new CompletableFuture<>();
        READS.startBlockingThread(() -> {
            // Settled BEFORE the pipe ends, so a reader finding the end early finds the extract's own failure too.
            try {
                extract.complete(this.readFileInto(handle, path, maxBytes, out));
            } catch (Throwable failure) {
                extract.completeExceptionally(failure);
            } finally {
                try {
                    out.close();
                } catch (IOException unclosed) {
                    // the reader's side is gone already
                }
            }
        });
        try (in) {
            T read = reading.read(in);
            in.transferTo(OutputStream.nullOutputStream());
            extract.join();
            return read;
        } catch (RuntimeException failed) {
            if (failed.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw failed;
        }
    }

    /**
     * Streams one file of the backup into {@code out} by {@code borg extract --stdout}, its byte count proved against
     * the list's size.
     *
     * @throws IOException when it is no regular file, is larger than {@code maxBytes}, or Borg did not give it whole
     */
    @Override
    public long readFileInto(@NonNull String handle, @NonNull String path, long maxBytes, @NonNull OutputStream out)
            throws IOException {
        BorgLists.Item item = this.listed.stat(path);
        this.requireReadable(path);
        if (item == null) {
            throw new FileNotFoundException(path);
        }
        if (item.kind() != FilesystemNodeKind.FILE) {
            throw new IOException(path + " is no regular file");
        }
        if (item.size() > maxBytes) {
            throw new IOException(path + " holds " + item.size() + " bytes, more than " + maxBytes);
        }
        long[] counted = {0};
        OutputStream counting = new FilterOutputStream(out) {
            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                counted[0] += length;
                this.out.write(bytes, offset, length);
            }
        };
        this.drained(List.of("extract", "--stdout", "--lock-wait", BorgBackups.LOCK_WAIT), path, counting,
            item.size(), HohenheimMicrocopy.INSTANCE_FILES.of("borg_download_reader").withArg("path", path)
                .withArg("backup", InstanceBackupModel.title(this.backup)));
        if (counted[0] != item.size()) {
            throw new IOException("Borg gave " + counted[0] + " of the " + item.size() + " bytes of " + path);
        }
        return counted[0];
    }

    @Override
    public boolean downloadsDirectories() {
        return true;
    }

    /** A tar ends in at least two blocks of zeros: what its last bytes must be for it to be whole. */
    private static final int TAR_END = 1024;

    /**
     * Streams a directory as Borg's own plain tar ({@code export-tar}), its entries named from its own name down.
     *
     * AIDEV-NOTE: a stream cut between two of Docker's frames ends like a whole one and Borg may still exit 0, so
     * the tar's own end is the proof: without its closing zero blocks the download fails, never ends as a whole one.
     */
    @Override
    public void writeTar(@NonNull String handle, @NonNull String directory, @NonNull OutputStream out)
            throws IOException {
        BorgLists.Item item = this.listed.stat(directory);
        this.requireReadable(directory);
        if (item == null || item.kind() != FilesystemNodeKind.DIRECTORY || "/".equals(directory)) {
            throw new FileNotFoundException(directory);
        }
        // The archive's path less one part per directory above the asked one: the tar holds <name>/...
        // AIDEV-NOTE: Borg 1.4 writes GNU tar and takes no --tar-format (Borg 2's option): given one, it refused the
        // whole command (seen 2026-12-18, "argument ARCHIVE: GNU").
        int above = directory.substring(1).split("/").length - 1;
        byte[] tail = new byte[TAR_END];
        long[] written = {0};
        OutputStream ending = new FilterOutputStream(out) {
            @Override
            public void write(int value) throws IOException {
                this.write(new byte[] {(byte) value}, 0, 1);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                int kept = Math.min(length, TAR_END);
                System.arraycopy(tail, kept, tail, 0, TAR_END - kept);
                System.arraycopy(bytes, offset + length - kept, tail, TAR_END - kept, kept);
                written[0] += length;
                this.out.write(bytes, offset, length);
            }
        };
        this.drained(List.of("export-tar", "--lock-wait", BorgBackups.LOCK_WAIT,
                "--strip-components", String.valueOf(above)), directory, ending, Long.MAX_VALUE,
            HohenheimMicrocopy.INSTANCE_FILES.of("borg_download_reader").withArg("path", directory)
                .withArg("backup", InstanceBackupModel.title(this.backup)));
        boolean whole = written[0] >= TAR_END;
        for (byte each : tail) {
            whole &= each == 0;
        }
        if (!whole) {
            throw new IOException("Borg's archive of " + directory + " ended before its end");
        }
    }

    /**
     * Runs one reading Borg command on the archive's path whose standard output is {@code out}, in the repository's
     * reading turn, named and stoppable.
     */
    private void drained(@NonNull List<String> command, @NonNull String path, @NonNull OutputStream out, long limit,
                         @NonNull Microcopy what) throws IOException {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(Objects.requireNonNull(storage()),
            HostModel.LOCAL_HOST_NAME);
        String archive = String.valueOf((Object) this.backup.get(InstanceBackupModel.REMOTE_KEY));
        List<String> arguments = new ArrayList<>(command);
        if ("export-tar".equals(command.getFirst())) {
            arguments.add(BorgHelper.ARCHIVE_PREFIX + archive);
            arguments.add("-");
        } else {
            arguments.add(BorgHelper.ARCHIVE_PREFIX + archive);
        }
        // The list judged every name: the archive's own path is the browse path without its leading slash.
        arguments.add(path.substring(1));
        BorgRuns.Stopper stop = new BorgRuns.Stopper();
        BorgHelper.Outcome outcome = BorgRuns.reading(repository.address(), what,
            (Integer) this.backup.get(InstanceBackupModel.ID), stop,
            () -> BorgHelper.drain(repository.serverName(), repository.address(), repository.pinned(),
                repository.secrets(), arguments, out, limit, stop));
        if (outcome.stopped()) {
            throw new IOException("the read of " + path + " was stopped");
        }
        if (outcome.exitCode() != 0) {
            throw new IOException("Borg could not read " + path + ": " + BorgHelper.lastLine(
                BorgBackups.messagesOf(outcome.errors())));
        }
    }

    private @Nullable Row storage() {
        Integer storageId = this.backup.get(InstanceBackupModel.TARGET_ID);
        return storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
    }

    // -- a backup is never written -------------------------------------------------------------------------------------

    private static @NonNull IOException readOnly() {
        return new IOException("A backup is read only");
    }

    @Override
    public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                          @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                        @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void makeDirectory(@NonNull String handle, @NonNull String path,
                              @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        throw readOnly();
    }

    @Override
    public void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                       @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress) throws IOException {
        throw readOnly();
    }

    @Override
    public <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                          @NonNull TreeRead<T> reading) throws IOException {
        throw new IOException("A backup's directory is read as a tar (writeTar), never as a tree");
    }
}
