package be.elevenways.hohenheim.server.recovery;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.StoredName;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.backup.files.FileSetList;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/**
 * The storages a recovery archive knows, with their keys, read without putting any Hohenheim back: the archive is opened
 * in a private folder of this process, and one backup or dump is unpacked from a storage into a folder.
 *
 * AIDEV-NOTE: nothing of the machine's own Hohenheim is read or written: the archive's database and keyring become this
 * process's own, in a folder that goes when this is closed. The database is brought to this program's schema there, so
 * an archive of an older version is read too. For an offline command's process alone, which ends after it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ArchivedStorages implements AutoCloseable {

    /** What an unpack needs free beside each byte of a stored backup: its sealed copy, its opened one, its files. */
    private static final int COPIES = 3;

    /** The folder itself as its list names it (FileSource.Found), made already. */
    private static final String ROOT = "./";

    /** An unpacked tar of a large folder on a slow disk. */
    private static final Duration UNTAR_LIMIT = Duration.ofHours(12);

    private final @NonNull Path folder;
    private final @NonNull String madeAt;

    private ArchivedStorages(@NonNull Path folder, @NonNull String madeAt) {
        this.folder = folder;
        this.madeAt = madeAt;
    }

    /**
     * One backup that lies in a storage, as its name tells it; only unpacking it proves that it opens.
     *
     * @param of the app or address by its name in the archive, else by its number, or the database's name
     */
    public record Kept(@NonNull StoredName name, @NonNull String of, long size) {
    }

    /** One line of what an unpack wrote, or of what to do with it. */
    @FunctionalInterface
    public interface Told {
        void line(@NonNull String line);
    }

    /**
     * Opens an archive apart.
     *
     * @param passphrase what it was sealed with, null for one in the clear
     * @throws IllegalStateException in plain words when it does not open
     */
    public static @NonNull ArchivedStorages open(@NonNull Path archive, char @Nullable [] passphrase)
            throws IOException {
        // A temporary folder is its owner's alone: it holds every key of the lost server.
        Path folder = Files.createTempDirectory("hohenheim-recovery-");
        boolean opened = false;
        try {
            Path database = folder.resolve("hohenheim.db");
            Path keyring = folder.resolve("encryption.keys");
            RecoveryArchive.Restored restored;
            try (ControlPlaneBackups.Opened plain = ControlPlaneBackups.open(archive, passphrase)) {
                restored = RecoveryArchive.restore(plain.file(), database, keyring);
            }
            FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(keyring));
            HohenheimDatabase.openApart(database);
            opened = true;
            return new ArchivedStorages(folder, restored.manifest().created());
        } finally {
            if (!opened) {
                FileTrees.deleteQuietly(folder);
            }
        }
    }

    @Override
    public void close() {
        HohenheimDatabase.closeDatasource();
        FieldEncryption.installKeyring(null);
        FileTrees.deleteQuietly(this.folder);
    }

    /** @return when the archive was made, as its manifest says it */
    public @NonNull String madeAt() {
        return this.madeAt;
    }

    /**
     * @param name one storage by its name, null for all
     * @return the storages the archive knows
     */
    public @NonNull List<Row> storages(@Nullable String name) {
        List<Row> storages = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find().orderBy(BackupTargetModel.ID, SortOrder.ASC)
                .all()) {
            if (name == null || name.equals(storage.get(BackupTargetModel.NAME))) {
                storages.add(storage);
            }
        }
        return storages;
    }

    /** @return every backup that lies in a storage of files, by what it is of, the newest first */
    public @NonNull List<Kept> list(@NonNull Row storage) throws IOException {
        List<StoredObject> objects;
        try {
            objects = BackupStorages.of(storage).objects("");
        } catch (StorageException failed) {
            throw new IOException(failed.getMessage(), failed);
        }
        List<Kept> kept = new ArrayList<>();
        for (StoredObject object : objects) {
            StoredName name = StoredName.of(object.key());
            if (name != null) {
                kept.add(new Kept(name, ownerOf(name), object.size()));
            }
        }
        kept.sort(Comparator.comparing((Kept each) -> each.name().what()).thenComparing(Kept::of)
            .thenComparing(each -> each.name().made(), Comparator.reverseOrder()));
        return kept;
    }

    private static @NonNull String ownerOf(@NonNull StoredName name) {
        Row owner = !name.own() ? null : switch (name.what()) {
            case APP -> Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.ID.eq(Integer.valueOf(name.owner()))).first();
            case SITE -> Models.get(SiteModel.class).find().withTrashed()
                .where(SiteModel.ID.eq(Integer.valueOf(name.owner()))).first();
            case DUMP -> null;
        };
        return switch (name.what()) {
            case APP -> owner == null ? "app number " + name.owner()
                : String.valueOf((Object) owner.get(InstanceModel.NAME));
            case SITE -> owner == null ? "address number " + name.owner()
                : String.valueOf((Object) owner.get(SiteModel.NAME));
            case DUMP -> name.owner();
        };
    }

    /**
     * Unpacks one backup, dump or list of an address's files into a folder that is empty or not there yet, checked from
     * its first byte to its last before its files are laid there.
     *
     * @param asTars whether an app's folders stay the tar files the backup holds them as, which keep who owned each
     *               file; unpacked, they are this process's user's
     * @throws IOException when it does not open or could not be read whole; what was unpacked until then is removed
     */
    public void unpack(@NonNull Row storage, @NonNull StoredName name, @NonNull Path into, boolean asTars,
                       @NonNull Told told) throws IOException {
        StorageAdapter files = BackupStorages.of(storage);
        boolean made = requireEmpty(into);
        boolean whole = false;
        try {
            switch (name.what()) {
                case APP -> unpackApp(files, name, into, asTars, told);
                case DUMP -> unpackDump(files, name, into, told);
                case SITE -> {
                    int count = unpackList(files, name.key(), into);
                    told.line("Wrote the " + count + " files of the address into " + into);
                }
            }
            whole = true;
        } finally {
            if (!whole) {
                try (DirectoryStream<Path> laid = Files.newDirectoryStream(into)) {
                    laid.forEach(FileTrees::deleteQuietly);
                }
                if (made) {
                    Files.deleteIfExists(into);
                }
            }
        }
    }

    /**
     * Writes what opens a Borg repository without Hohenheim into a folder that is empty or not there yet: its sheet,
     * with the passphrase and the commands, and the key this installation signs in to its server with.
     */
    public void writeBorgSheet(@NonNull Row storage, @NonNull Path into, @NonNull Told told) throws IOException {
        byte[] words = BorgSheet.sheetOffline(storage).getBytes(StandardCharsets.UTF_8);
        byte[] signIn = (BorgSheet.signInKeyOf(storage).strip() + "\n").getBytes(StandardCharsets.UTF_8);
        requireEmpty(into);
        Path sheet = into.resolve("borg-sheet.txt");
        try (OutputStream out = ownerOnly(sheet)) {
            out.write(words);
        }
        Path key = into.resolve("ssh-key");
        try (OutputStream out = ownerOnly(key)) {
            out.write(signIn);
        }
        told.line("Wrote " + sheet + ": where the repository is, its passphrase, and the commands that list and unpack"
            + " it with Borg 1.4 on any machine.");
        told.line("Wrote " + key + ", the key its server lets this Hohenheim in with: export BORG_RSH=\"ssh -i " + key
            + "\" before those commands.");
        told.line("Keep or remove both: who has them opens every backup in the repository.");
    }

    /** @return whether the folder was made here */
    private static boolean requireEmpty(@NonNull Path into) throws IOException {
        if (!Files.exists(into)) {
            Files.createDirectories(into);
            Files.setPosixFilePermissions(into, PosixFilePermissions.fromString("rwx------"));
            return true;
        }
        if (!Files.isDirectory(into)) {
            throw new IOException(into + " is not a folder");
        }
        try (DirectoryStream<Path> stands = Files.newDirectoryStream(into)) {
            if (stands.iterator().hasNext()) {
                throw new IOException(into + " is not empty: give a folder that is, or one that is not there yet");
            }
        }
        return false;
    }

    // -- an app's backup ----------------------------------------------------------------------------------------------

    private static void unpackApp(@NonNull StorageAdapter files, @NonNull StoredName name, @NonNull Path into,
                                  boolean asTars, @NonNull Told told) throws IOException {
        Path work = Files.createDirectory(into.resolve(".opening"));
        Path sealed = work.resolve("backup.hib");
        long size;
        try {
            StoredObject object = files.stat(name.key());
            size = object == null ? 0 : object.size();
        } catch (StorageException failed) {
            throw new IOException(failed.getMessage(), failed);
        }
        requireRoom(into, Math.multiplyExact(size, COPIES));
        try (InputStream stored = BackupStorages.open(files, name.key())) {
            Files.copy(stored, sealed);
        }
        BackupArchive.Opened opened = BackupArchive.openVerified(sealed, work, keys());
        Files.delete(sealed);
        BackupManifest manifest = opened.manifest();
        told.line("App " + manifest.instanceName() + ", backed up at " + manifest.created() + ", a "
            + manifest.kind() + (manifest.imageReference() == null ? "" : " of image " + manifest.imageReference()));
        try (ZipFile zip = new ZipFile(opened.zip().toFile());
             InputStream said = zip.getInputStream(zip.getEntry(BackupArchive.MANIFEST_ENTRY));
             OutputStream out = ownerOnly(into.resolve("settings.json"))) {
            said.transferTo(out);
        }
        told.line("settings.json - what it was: its settings, variables and the passwords among them, its folders'"
            + " places");
        for (Map.Entry<String, Path> file : BackupArchive.extractApplication(opened, into.resolve("program"))
                .entrySet()) {
            told.line("program/" + file.getKey() + (manifest.application() != null
                && file.getKey().equals(manifest.application().image().file())
                ? " - the image it ran on: docker load -i gives it back" : " - the program it ran"));
        }
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            told.line("folders/" + volume.declaration().name() + " - its folder "
                + volume.declaration().containerPath());
        }
        lay(BackupArchive.extractHostVolumes(opened, work.resolve("host")), into.resolve("folders"), asTars);
        for (BackupManifest.FolderEntry folder : manifest.folders()) {
            told.line("own-folders/" + folder.name() + " - a shared folder it owned");
        }
        lay(BackupArchive.extractFolders(opened, work.resolve("own")), into.resolve("own-folders"), asTars);
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            told.line("volumes/" + volume.name() + " - " + (volume.containerPath().isBlank() ? "the whole of it"
                : "its Docker volume " + volume.containerPath()));
        }
        // An exported machine is one file of its daemon's own, never a tar of files to lay out.
        lay(BackupArchive.extractVolumes(opened, work.resolve("volumes")), into.resolve("volumes"),
            asTars || BackupManifest.PAYLOAD_INSTANCE_EXPORT.equals(manifest.payload()));
        for (Map.Entry<String, Path> disk : BackupArchive.extractDisks(opened, into.resolve("disks")).entrySet()) {
            told.line("disks/" + disk.getValue().getFileName() + " - its data disk " + disk.getKey());
        }
        for (BackupManifest.WriteOnceEntry folder : manifest.writeOnce()) {
            String path = "folders/" + folder.declaration().name();
            int count = unpackList(files, folder.listKey(), into.resolve(path));
            told.line(path + " - its folder " + folder.declaration().containerPath()
                + ", whose files never change: " + count + " files");
        }
        for (BackupManifest.VolumeDeclaration left : manifest.notKept()) {
            told.line("Not in the backup, as the app said it needs no keeping: its folder " + left.containerPath());
        }
        FileTrees.deleteQuietly(work);
        told.line(asTars ? "The folders are tar files: as root, tar -xpf <file> -C <folder> gives every file the owner"
                + " it had."
            : "The files belong to " + System.getProperty("user.name") + " now. Who owned them is in the backup:"
                + " unpack it again with --as-tars when that matters.");
    }

    /** Lays each tar out as a folder of its name, or as the tar itself. */
    private static void lay(@NonNull Map<String, Path> tars, @NonNull Path into, boolean asTars) throws IOException {
        for (Map.Entry<String, Path> tar : tars.entrySet()) {
            Files.createDirectories(into);
            if (asTars) {
                Files.move(tar.getValue(), inside(into, tar.getKey() + ".tar"));
                continue;
            }
            Path folder = Files.createDirectories(inside(into, tar.getKey()));
            ProcessOutcome outcome = Subprocess.of("tar", "-x", "-p", "-f", tar.getValue().toString(), "-C",
                folder.toString()).timeout(UNTAR_LIMIT).run();
            if (!outcome.succeeded()) {
                throw new IOException("The folder " + tar.getKey() + " could not be unpacked: "
                    + outcome.failureText());
            }
            Files.delete(tar.getValue());
        }
    }

    // -- a database's dump --------------------------------------------------------------------------------------------

    private static void unpackDump(@NonNull StorageAdapter files, @NonNull StoredName name, @NonNull Path into,
                                   @NonNull Told told) throws IOException {
        String file = name.key().substring(name.key().lastIndexOf('/') + 1).replaceFirst("\\.hdb$", "");
        Path plain = inside(into, name.owner() + "-" + file);
        DumpSource.Sealed.Read read;
        try (InputStream stored = BackupStorages.open(files, name.key()); OutputStream out = ownerOnly(plain)) {
            read = DumpSource.Sealed.read(stored, name.key(), keys(), null, out);
        }
        told.line("Wrote the dump of database " + name.owner() + ", " + read.plainBytes() + " bytes, to " + plain);
        DumpLoads.say(plain, told);
    }

    // -- a list of files ----------------------------------------------------------------------------------------------

    /** @return how many files it wrote, each checked whole as it was read */
    private static int unpackList(@NonNull StorageAdapter files, @NonNull String listKey, @NonNull Path into)
            throws IOException {
        FileSets sets = new FileSets(files, FileSets.prefixOf(listKey), keys());
        List<FileSetList.Entry> entries = new ArrayList<>(sets.read(listKey).values());
        requireRoom(Files.createDirectories(into), entries.stream().mapToLong(FileSetList.Entry::size).sum());
        sets.requireThere(entries);
        int[] written = new int[1];
        sets.openEach(entries, (entry, plain) -> {
            if (ROOT.equals(entry.path())) {
                return;
            }
            Path path = inside(into, entry.path());
            if (entry.folder()) {
                Files.createDirectories(path);
                return;
            }
            Files.createDirectories(path.getParent());
            Files.copy(plain, path);
            Files.setLastModifiedTime(path, FileTime.from(entry.modified()));
            written[0]++;
        });
        return written[0];
    }

    // -- what they share ----------------------------------------------------------------------------------------------

    /** @return the path in a folder, refused when the name leads out of it */
    private static @NonNull Path inside(@NonNull Path folder, @NonNull String name) throws IOException {
        Path root = folder.toAbsolutePath().normalize();
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IOException("The backup names a file outside its folder: " + name);
        }
        return path;
    }

    private static @NonNull OutputStream ownerOnly(@NonNull Path file) throws IOException {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.newOutputStream(file, StandardOpenOption.WRITE);
    }

    private static void requireRoom(@NonNull Path folder, long bytes) throws IOException {
        long free = Files.getFileStore(folder).getUsableSpace();
        if (free < bytes) {
            throw new IOException("Unpacking it takes up to " + bytes / 1_000_000 + " MB, and " + folder + " has "
                + free / 1_000_000 + " MB free: give a folder on a larger disk");
        }
    }

    private static @NonNull BackupKeys keys() {
        return BackupKeys.of(FieldEncryption.requireKeyring());
    }
}
