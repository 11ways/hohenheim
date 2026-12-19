package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.RestoreCapacity;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * A backup in a Borg repository read for its restore (design BG0 module 3): its manifest, what Borg says each of its
 * folders and program files holds, those files fetched, and each folder written into an empty folder of the app by a
 * helper of its own; the restore itself is the one every backup has (InstanceBackups).
 *
 * AIDEV-NOTE: an archive may be one no row of this Hohenheim made (found): nothing it says is obeyed unchecked. Its
 * manifest is read up to {@link #MANIFEST_LIMIT} and parsed strictly (BackupManifest.fromMap: plain folder names,
 * each once); a Borg archive's manifest carrying a daemon volume, a disk, or a folder under another name than its own
 * is refused; every size a restore judges room by is Borg's own list of the archive, never the manifest's; the
 * repository must answer with the id the storage holds and the archive with the id its row recorded. A folder is
 * written by a helper binding that one empty folder alone, without the cache volume, so no path of the archive
 * reaches anything else; its entries are counted back against Borg's list before it counts as fetched.
 *
 * AIDEV-NOTE: every command here only reads the repository (list, extract): Borg takes its shared lock and nothing
 * else is written there; Hohenheim never breaks a lock.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgRestores {

    /** The most a manifest may hold: it carries config files and variables, never data. */
    public static final long MANIFEST_LIMIT = 16L * 1024 * 1024;

    /** The most folders, folders not kept, variables or config files one manifest may name. */
    static final int MOST_NAMED = 1024;

    /** What a folder an app owns may be called in an archive's manifest. */
    private static final Pattern OWNED_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,62}");

    /** How long one folder's extract may run: terabytes over a slow line take days. */
    static final Duration EXTRACT_WAIT = Duration.ofDays(3);

    /** Where an archive holds the app's kept folders: {@code data/<folder>}. */
    private static final String DATA = "data/";

    /** Where an archive holds the folders the app owns: {@code shared/<folder>}. */
    private static final String SHARED = "shared/";

    /** Where an archive holds the program files: {@code hohenheim/application/<file>}. */
    private static final String PROGRAM = "hohenheim/" + BackupArchive.APPLICATION_PREFIX;

    private BorgRestores() {
    }

    /** Where an archive holds a guest held whole: {@code guest/}, its {@code rootfs} below it. */
    private static final String GUEST = "guest";

    /** The largest root disk a guest's manifest may declare, in GiB. */
    private static final int MOST_ROOT_GB = 1024 * 1024;

    /** The longest ID mapping a guest's manifest may carry, in characters. */
    private static final int MOST_IDMAP = 16 * 1024;

    /** What a machine's state file below {@code guest/} may be named: its firmware variables, or one TPM's state. */
    private static final Pattern MACHINE_STATE = Pattern.compile(
        "qemu\\.nvram|tpm\\.[A-Za-z0-9][A-Za-z0-9_-]{0,62}/tpm2-00\\.permall");

    /** What a machine's data disk device may be named, as Hohenheim's device names are. */
    private static final Pattern DEVICE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,62}");

    /** The most data disks a machine's manifest may name. */
    private static final int MOST_DISKS = 64;

    /**
     * Names what a guest's section of a manifest may not say, which is untrusted input: anything but a system
     * container or a virtual machine on a plainly named pool, a data disk of a system container (Hohenheim gives data
     * disks to machines alone), a root disk larger than any, an ID mapping that is no list of Incus's map entries
     * (a machine has none), and for a machine a root size it does not state, a data disk not plainly named or sized,
     * or a state file that is not its firmware variables or a TPM's state.
     *
     * @return why it is refused, null when it says nothing refused
     */
    private static @Nullable String guestRefusal(@NonNull BackupManifest manifest) {
        BackupManifest.GuestEntry guest = manifest.guest();
        boolean machine = guest != null && BackupManifest.GuestEntry.TYPE_MACHINE.equals(guest.type());
        if (guest == null || !machine && !BackupManifest.GuestEntry.TYPE_CONTAINER.equals(guest.type())) {
            return "it names no system container and no virtual machine";
        }
        // The same plain-name form a folder an app owns has: what an Incus pool and driver are named.
        if (!OWNED_NAME.matcher(guest.pool()).matches() || !OWNED_NAME.matcher(guest.poolDriver()).matches()) {
            return "its guest's pool is not named plainly";
        }
        if (guest.rootDiskGb() != null && guest.rootDiskGb() > MOST_ROOT_GB) {
            return "its guest's root disk is larger than any guest's";
        }
        if (!machine) {
            if (!guest.disks().isEmpty()) {
                return "it names data disks of a system container, which Hohenheim never attaches to one";
            }
            return guest.idmap() == null || isIdmap(guest.idmap()) ? null
                : "its guest's ID mapping is not one Incus writes";
        }
        if (guest.idmap() != null) {
            return "it names an ID mapping of a virtual machine, which has none";
        }
        long mostBytes = ByteUnit.GIGABYTE.bytes(MOST_ROOT_GB);
        if (guest.rootBytes() == null || guest.rootBytes() < 1 || guest.rootBytes() > mostBytes) {
            return "its machine's root disk size is not stated, or larger than any guest's";
        }
        if (guest.disks().size() > MOST_DISKS) {
            return "it names more data disks than any machine has";
        }
        Set<String> devices = new HashSet<>();
        for (BackupManifest.GuestDisk disk : guest.disks()) {
            if (!DEVICE_NAME.matcher(disk.device()).matches() || "root".equals(disk.device())
                    || !devices.add(disk.device())) {
                return "a data disk of its machine is not named plainly, or named twice";
            }
            if (disk.sizeGb() == null || disk.sizeGb() < 1 || disk.sizeGb() > MOST_ROOT_GB) {
                return "a data disk of its machine states no size, or one larger than any";
            }
        }
        if (guest.stateFiles().size() > MOST_DISKS || new HashSet<>(guest.stateFiles()).size()
                != guest.stateFiles().size()) {
            return "it names more state files than a machine keeps";
        }
        for (String file : guest.stateFiles()) {
            if (!MACHINE_STATE.matcher(file).matches()) {
                return "it names a state file that is no machine's firmware variables or TPM state";
            }
        }
        return null;
    }

    /** @return whether {@code text} is an ID mapping as Incus writes one: a JSON list of entries of flags and numbers */
    private static boolean isIdmap(@NonNull String text) {
        if (text.length() > MOST_IDMAP || !(parse(text) instanceof List<?> entries) || entries.size() > MOST_NAMED) {
            return false;
        }
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> fields) || fields.isEmpty() || fields.size() > 8) {
                return false;
            }
            for (Map.Entry<?, ?> field : fields.entrySet()) {
                if (!(field.getKey() instanceof String key) || !OWNED_NAME.matcher(key).matches()
                        || !(field.getValue() instanceof Boolean || field.getValue() instanceof Number)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * One archive read for its restore.
     *
     * @param storage  the storage row it is in
     * @param archive  its name in the repository
     * @param manifest its manifest, each kept folder's size the bytes Borg lists for it
     * @param entries  per kept folder, the entries Borg lists under it: what its extract must count back
     * @param bytes    per kept folder and program file, the bytes Borg lists for it
     * @param found    whether no row of this Hohenheim recorded making it
     * @param owned    per folder the app owns, the entries Borg lists under it
     * @param guestEntries the entries Borg lists under {@code guest/} of a guest's archive, 0 for an app's
     * @param guestBytes   the bytes Borg lists under {@code guest/}, 0 for an app's
     * @param volumeEntries per Docker volume of an archive of them, by its position, the entries Borg lists under
     *                      {@code volumes/<position>}: what its fill must count back
     */
    public record Opened(@NonNull Row storage, @NonNull String archive, @NonNull BackupManifest manifest,
                         @NonNull Map<String, Long> entries, @NonNull Map<String, Long> bytes, boolean found,
                         @NonNull Map<String, Long> owned, long guestEntries, long guestBytes,
                         @NonNull Map<String, Long> volumeEntries) {

        /** @return the bytes the guest writes into its pool (BackupManifest.GuestEntry#restoreBytes), 0 for an app */
        public long restoreBytes() {
            BackupManifest.GuestEntry guest = this.manifest.guest();
            return guest == null ? this.guestBytes : guest.restoreBytes(this.guestBytes);
        }
    }

    /** @return whether the backup lies in a Borg repository */
    public static boolean inRepository(@NonNull Row backup) {
        return BorgBackups.isBorg(storageOf(backup));
    }

    /**
     * Reads a backup's manifest and measures what its archive holds, changing nothing anywhere.
     *
     * @throws Violations naming why it cannot be restored from: the repository unread or another one answering, the
     *                    archive not the recorded one, its manifest unreadable or refused, a folder it names absent
     */
    public static @NonNull Opened open(@NonNull Row backup) {
        Row storage = Objects.requireNonNull(storageOf(backup), "a Borg backup's storage");
        String archive = String.valueOf((Object) backup.get(InstanceBackupModel.REMOTE_KEY));
        String storageName = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        Map<String, Object> summary = RawValues.map(backup.get(InstanceBackupModel.SUMMARY));
        // Its name is data handed to a helper: only Hohenheim's own name form is ever read (the read makes no other).
        if (!BorgBackups.OUR_NAME.matcher(archive).matches()) {
            throw refused("borg_restore_manifest_refused", storageName, archive,
                Microcopy.literal("its name is not one Hohenheim gives"));
        }
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        BackupManifest manifest = readManifest(repository, archive);
        boolean guest = BackupManifest.PAYLOAD_BORG_GUEST.equals(manifest.payload());
        // A system container and a virtual machine come back from their archive, each by its own fill.
        requireSafe(manifest, storageName, archive);
        List<String> paths = new ArrayList<>();
        if (guest) {
            paths.add(GUEST);
        }
        // A machine's images measured one by one: their lengths are what its room counts, never the declared sizes.
        Map<String, String> images = imagePaths(manifest.guest());
        paths.addAll(images.values());
        manifest.hostVolumes().forEach(volume -> paths.add(DATA + volume.declaration().name()));
        manifest.folders().forEach(owned -> paths.add(SHARED + owned.name()));
        // A Docker volume is held at its position alone (BackupManifest checks it): no name of the manifest is a path.
        manifest.volumes().forEach(volume -> paths.add(BackupArchive.VOLUME_PREFIX + volume.file()));
        if (manifest.application() != null) {
            paths.add(PROGRAM + manifest.application().artifact().file());
            paths.add(PROGRAM + manifest.application().image().file());
        }
        BorgHelper.Outcome measured = read(repository, List.of("hohenheim-measure",
            BorgHelper.ARCHIVE_PREFIX + archive), paths, Map.of(), 0);
        if (measured.exitCode() != 0 || measured.stopped()) {
            throw refused("borg_restore_unread", storageName, archive, BorgBackups.failureWords(measured));
        }
        String output = measured.output();
        int split = output.indexOf("hohenheim-measured ");
        Map<String, Object> listed = RawValues.map(parse(split < 0 ? output : output.substring(0, split)));
        Object answered = RawValues.map(listed.get("repository")).get("id");
        if (!repository.id().equals(String.valueOf(answered))) {
            throw Violations.ofForm(words("borg_restore_another_repository").withArg("storage", storageName));
        }
        String archiveId = null;
        for (Object each : RawValues.list(listed.get("archives"))) {
            Map<String, Object> entry = RawValues.map(each);
            if (archive.equals(entry.get("name")) || archive.equals(entry.get("archive"))) {
                archiveId = entry.get("id") == null ? null : String.valueOf(entry.get("id"));
            }
        }
        Object recorded = summary.get(InstanceBackupModel.SUMMARY_ARCHIVE_ID);
        if (archiveId == null || recorded != null && !recorded.equals(archiveId)) {
            throw refused("borg_restore_archive_changed", storageName, archive, null);
        }
        Map<String, Long> bytes = new LinkedHashMap<>();
        Map<String, Long> entries = new LinkedHashMap<>();
        for (String line : output.substring(Math.max(0, split)).split("\n")) {
            String[] parts = line.strip().split(" ");
            if (parts.length == 4 && "hohenheim-measured".equals(parts[0]) && paths.contains(parts[1])) {
                try {
                    bytes.put(parts[1], Long.parseLong(parts[2]));
                    entries.put(parts[1], Long.parseLong(parts[3]));
                } catch (NumberFormatException unread) {
                    throw refused("borg_restore_unread", storageName, archive, Microcopy.literal(line.strip()));
                }
            }
        }
        for (String path : paths) {
            if (entries.getOrDefault(path, 0L) < 1) {
                throw Violations.ofForm(words("borg_restore_folder_missing").withArg("storage", storageName)
                    .withArg("archive", archive).withArg("folder", path));
            }
        }
        Map<String, Long> folderEntries = new LinkedHashMap<>();
        Map<String, Long> folderBytes = new LinkedHashMap<>();
        List<BackupManifest.HostVolumeEntry> sized = new ArrayList<>();
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            String name = volume.declaration().name();
            long held = bytes.get(DATA + name);
            folderEntries.put(name, entries.get(DATA + name));
            folderBytes.put(name, held);
            sized.add(new BackupManifest.HostVolumeEntry(volume.declaration(),
                new BackupManifest.PayloadEntry(volume.payload().file(), "", held)));
        }
        Map<String, Long> ownedEntries = new LinkedHashMap<>();
        List<BackupManifest.FolderEntry> ownedSized = new ArrayList<>();
        for (BackupManifest.FolderEntry owned : manifest.folders()) {
            ownedEntries.put(owned.name(), entries.get(SHARED + owned.name()));
            ownedSized.add(new BackupManifest.FolderEntry(owned.name(), owned.quotaBytes(), owned.group(),
                owned.uses(), new BackupManifest.PayloadEntry(owned.payload().file(), "",
                    bytes.get(SHARED + owned.name())), owned.usedBytes()));
        }
        if (manifest.application() != null) {
            for (BackupManifest.PayloadEntry program : List.of(manifest.application().artifact(),
                    manifest.application().image())) {
                folderBytes.put(program.file(), bytes.get(PROGRAM + program.file()));
            }
        }
        // Each Docker volume sized as Borg lists it, never as the untrusted manifest says: the room a restore judges.
        List<BackupManifest.VolumeEntry> volumesSized = new ArrayList<>();
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            volumesSized.add(new BackupManifest.VolumeEntry(volume.name(), volume.containerPath(), volume.file(), "",
                bytes.get(BackupArchive.VOLUME_PREFIX + volume.file())));
        }
        BackupManifest.GuestEntry guestEntry = manifest.guest();
        if (!images.isEmpty()) {
            guestEntry = measuredImages(Objects.requireNonNull(guestEntry), images, bytes, storageName, archive);
        }
        BackupManifest measuredManifest = new BackupManifest(manifest.version(), manifest.created(),
            manifest.controllerVersion(), manifest.instanceName(), manifest.kind(), manifest.payload(),
            manifest.settings(), manifest.imageReference(), manifest.imageId(), manifest.installMedia(),
            manifest.extraNics(), manifest.ownership(), manifest.containerPort(), manifest.portProtocol(),
            List.copyOf(volumesSized), manifest.disks(), List.copyOf(sized), manifest.profile(), manifest.application(),
            List.copyOf(ownedSized), manifest.moved(), manifest.notKept(), guestEntry);
        Map<String, Long> volumeEntries = new LinkedHashMap<>();
        manifest.volumes().forEach(volume -> volumeEntries.put(volume.file(),
            entries.get(BackupArchive.VOLUME_PREFIX + volume.file())));
        return new Opened(storage, archive, measuredManifest, folderEntries, folderBytes,
            Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_FOUND)), ownedEntries,
            guest ? entries.get(GUEST) : 0L, guest ? bytes.get(GUEST) : 0L, volumeEntries);
    }

    /** @return per disk image of a machine's archive, its device to its path there; none for any other archive */
    private static @NonNull Map<String, String> imagePaths(BackupManifest.@Nullable GuestEntry guest) {
        Map<String, String> images = new LinkedHashMap<>();
        if (guest == null || !BackupManifest.GuestEntry.TYPE_MACHINE.equals(guest.type())) {
            return images;
        }
        images.put(IncusDefinitions.ROOT_DEVICE, GUEST + "/root.img");
        for (int at = 0; at < guest.disks().size(); at++) {
            images.put(guest.disks().get(at).device(), "disks/" + (at + 1) + "/root.img");
        }
        return images;
    }

    /**
     * A machine's guest section with each image's length as Borg lists it.
     *
     * AIDEV-NOTE: an archive made before the manifest recorded lengths (2c8bc0c1c up to the repair of run 291) gets
     * them from this list alone; a recorded one is untrusted and must be the listed one; what an image writes is
     * refused above its length either way.
     *
     * @param listed the bytes Borg lists per measured path
     * @throws Violations when a recorded length is not the listed one, or a written figure exceeds its image's length
     */
    private static BackupManifest.@NonNull GuestEntry measuredImages(BackupManifest.@NonNull GuestEntry guest,
                                                                    @NonNull Map<String, String> images,
                                                                    @NonNull Map<String, Long> listed,
                                                                    @NonNull String storageName,
                                                                    @NonNull String archive) {
        Map<String, Long> lengths = new LinkedHashMap<>();
        images.forEach((device, path) -> lengths.put(device, listed.get(path)));
        if (guest.lengths() != null && !guest.lengths().equals(lengths)) {
            throw refused("borg_restore_manifest_refused", storageName, archive, Microcopy.literal("its images'"
                + " lengths " + guest.lengths() + " are not those Borg lists, " + lengths));
        }
        if (guest.written() != null) {
            for (Map.Entry<String, Long> image : lengths.entrySet()) {
                if (guest.written().get(image.getKey()) > image.getValue()) {
                    throw refused("borg_restore_manifest_refused", storageName, archive, Microcopy.literal("what its"
                        + " image " + image.getKey() + " writes is more than its length Borg lists"));
                }
            }
        }
        return guest.withLengths(lengths);
    }

    /**
     * Fetches the program files an application's archive carries into {@code directory}, each checked against the
     * checksum its manifest names.
     *
     * @param limit the most one may hold
     * @return each file by its name in the manifest
     * @throws IOException naming the file that is larger than the limit, could not be read or is not the one named
     */
    public static @NonNull Map<String, Path> application(@NonNull Opened opened, @NonNull Path directory, long limit)
            throws IOException {
        BackupManifest.ApplicationEntry application = opened.manifest().application();
        if (application == null) {
            return Map.of();
        }
        Files.createDirectories(directory);
        Map<String, Path> files = new LinkedHashMap<>();
        Map<String, Path> collect = new LinkedHashMap<>();
        List<String> paths = new ArrayList<>();
        for (BackupManifest.PayloadEntry program : List.of(application.artifact(), application.image())) {
            Long held = opened.bytes().get(program.file());
            if (held == null || held > limit) {
                throw new IOException("The program file " + program.file() + " holds " + held
                    + " bytes, more than the " + limit + " a restore takes");
            }
            Path local = directory.resolve(program.file());
            files.put(program.file(), local);
            collect.put("/" + PROGRAM + program.file(), local);
            paths.add(PROGRAM + program.file());
        }
        BorgBackups.Repository repository = BorgBackups.repositoryOf(opened.storage(), HostModel.LOCAL_HOST_NAME);
        List<String> arguments = new ArrayList<>(List.of("extract", "--lock-wait", BorgBackups.LOCK_WAIT,
            BorgHelper.ARCHIVE_PREFIX + opened.archive()));
        BorgHelper.Outcome fetched = read(repository, arguments, paths, collect, limit);
        if (fetched.exitCode() != 0) {
            throw new IOException("Borg could not fetch the program files: " + BorgHelper.lastLine(
                BorgBackups.messagesOf(fetched.errors())));
        }
        for (BackupManifest.PayloadEntry program : List.of(application.artifact(), application.image())) {
            if (!program.sha256().equals(BackupArchive.sha256Of(files.get(program.file())))) {
                throw new IOException("The program file " + program.file() + " is not the one its manifest names");
            }
        }
        return files;
    }

    /**
     * @return the filler writing each kept folder of the archive into an empty folder of the app on its server, by a
     *         helper of its own, its entries counted back; each entry given to {@code ownerUid} when one is named
     */
    public static InstanceVolumes.@NonNull Filler filler(@NonNull Opened opened, int instanceId,
                                                        @NonNull String serverName, @Nullable Integer ownerUid) {
        return filler(opened, instanceId, serverName, ownerUid, DATA, opened.entries());
    }

    /**
     * @return the filler writing each folder the app owns, as the archive holds it, into an empty folder on the
     *         folders' server, by a helper of its own there, owners kept by number, no file keeping a set-id bit (a
     *         file storage's confined put back) and its entries counted back
     */
    public static InstanceVolumes.@NonNull Filler ownedFiller(@NonNull Opened opened, int instanceId,
                                                             @NonNull String serverName) {
        return filler(opened, instanceId, serverName, null, SHARED, opened.owned());
    }

    /** @return the filler of {@code listed}'s folders, each extracted by {@link #extract} into its empty folder */
    private static InstanceVolumes.@NonNull Filler filler(@NonNull Opened opened, int instanceId,
                                                         @NonNull String serverName, @Nullable Integer ownerUid,
                                                         @NonNull String prefix, @NonNull Map<String, Long> listed) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(opened.storage(), serverName);
        String storageName = repository.storage();
        return (name, hostPath, onArea) -> {
            Long expected = listed.get(name);
            if (expected == null) {
                throw Violations.ofForm(words("borg_restore_folder_missing").withArg("storage", storageName)
                    .withArg("archive", opened.archive()).withArg("folder", name));
            }
            List<String> arguments = new ArrayList<>(List.of("hohenheim-extract",
                BorgHelper.ARCHIVE_PREFIX + opened.archive(), prefix + name, String.valueOf(expected),
                ownerUid != null ? String.valueOf(ownerUid) : "keep"));
            if (SHARED.equals(prefix)) {
                arguments.add("confined");
            }
            extract(repository, serverName, name, arguments, BorgHelper.Launch.writing(instanceId, hostPath,
                "/" + prefix + name));
        };
    }

    /**
     * Fills the app's own stopped guest made empty ({@code NativeSnapshotSupport.createEmpty}) from a guest's archive,
     * by a helper of its own on the Docker that runs the app's helpers, each entry counted back against Borg's list.
     *
     * AIDEV-NOTE: the helper writes nowhere but the guest's folder, which the bind guard recomputes from the daemon
     * and admits only while the guest is stopped (ContainerHardening.FILLS_GUEST), under the one profile that keeps
     * owners, set-id bits, ACLs and file capabilities (GUEST_FILLER). A run that ended well without saying its count
     * back is no success: it is refused, and the guest is never started from it.
     *
     * @param serverName the server whose Docker runs the app's helpers (BorgBackups.serverOf)
     * @param handle     the guest's handle
     * @param folder     the guest's own folder on that machine
     * @return each path of the archive not put back (a device node), in Borg's order
     * @throws Violations naming why it is not filled whole
     */
    public static @NonNull List<String> fillGuest(@NonNull Opened opened, int instanceId, @NonNull String serverName,
                                                  @NonNull String handle, @NonNull String folder) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(opened.storage(), serverName);
        BorgHelper.Outcome filled = extract(repository, serverName, GUEST, List.of("hohenheim-guest",
            BorgHelper.ARCHIVE_PREFIX + opened.archive(), String.valueOf(opened.guestEntries())),
            BorgHelper.Launch.fillingGuest(instanceId, handle, folder));
        if (lineOf(filled.output(), GUEST_COUNTED) == null) {
            throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", GUEST)
                .withArg("storage", repository.storage()).withArg("reason",
                    Microcopy.literal("its count back could not be read, so it is not taken as whole")));
        }
        List<String> notPutBack = new ArrayList<>();
        for (String line : filled.output().split("\n")) {
            if (line.startsWith(NOT_PUT_BACK)) {
                notPutBack.add(line.substring(NOT_PUT_BACK.length()));
            }
        }
        return List.copyOf(notPutBack);
    }

    /** What the helper's script says once a folder's entries are all there ({@code hohenheim-extract}). */
    private static final String EXTRACT_COUNTED = "hohenheim-read-back: ";

    /**
     * Fills a new app's EMPTY Docker volumes from its archive of them, never started on: each by a helper of its own on
     * the Docker holding them, bound writable by its daemon name at {@code /volumes/<position>}, extracted with owners
     * kept by number as archived and its entries counted back against Borg's list.
     *
     * AIDEV-NOTE: the names are the new app's own, recomputed from its definition by the caller; the bind guard
     * admits each only as one its restoring landing made (InstanceBackups.isFillableVolumeOf). Links and odd entries go
     * as an app's folder's do (hohenheim-extract: a device node refused, a link put back as a link). A run that ended
     * well without saying its count back is no success.
     *
     * @param serverName the server whose Docker holds the volumes (the app's own)
     * @param volumes    each volume's daemon name by its position in the archive
     * @throws Violations naming the volume not filled whole
     */
    public static void fillVolumes(@NonNull Opened opened, int instanceId, @NonNull String serverName,
                                   @NonNull Map<String, String> volumes) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(opened.storage(), serverName);
        for (Map.Entry<String, String> volume : volumes.entrySet()) {
            String path = BackupArchive.VOLUME_PREFIX + volume.getKey();
            Long expected = opened.volumeEntries().get(volume.getKey());
            if (expected == null) {
                throw Violations.ofForm(words("borg_restore_folder_missing").withArg("storage", repository.storage())
                    .withArg("archive", opened.archive()).withArg("folder", path));
            }
            BorgHelper.Outcome filled = extract(repository, serverName, path, List.of("hohenheim-extract",
                BorgHelper.ARCHIVE_PREFIX + opened.archive(), path, String.valueOf(expected), "keep"),
                BorgHelper.Launch.fillingVolumes(instanceId, Map.of(volume.getValue(), "/" + path)));
            String counted = lineOf(filled.output(), EXTRACT_COUNTED);
            if (counted == null || !counted.equals(expected + " entries of " + path + " are there")) {
                throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", path)
                    .withArg("storage", repository.storage()).withArg("reason",
                        Microcopy.literal("its count back could not be read, so it is not taken as whole")));
            }
        }
    }

    /** What the helper says before each path of a guest's archive it does not put back. */
    private static final String NOT_PUT_BACK = "hohenheim-not-put-back: ";

    /** What the helper says once every entry it put back of a guest was counted back. */
    private static final String GUEST_COUNTED = "hohenheim-guest-counted: ";

    /** What the helper says once every entry it put back of a machine was counted back. */
    private static final String MACHINE_COUNTED = "hohenheim-machine-counted: ";

    /** What the helper says of each state file of a machine it found in place after the fill. */
    private static final String STATE_CONFIRMED = "hohenheim-state-confirmed: ";

    /**
     * Fills the app's own never started machine made empty ({@code NativeSnapshotSupport.createEmpty}) from a
     * machine's archive, by a helper of its own on the Docker that runs the app's helpers: its root image, firmware
     * variables and TPM state into its folder, each data disk's image into its new volume, all counted back.
     *
     * AIDEV-NOTE: a machine started without its firmware variables or TPM state gets new ones from Incus, which loses
     * what a disk encryption sealed there: so the fill succeeds only once its helper confirmed EVERY state file the
     * manifest names, line by line; a run that ended well without confirming all of them is refused, and the caller
     * never starts the machine from it. The binds are recomputed from the daemon by the bind guard
     * (ContainerHardening.FILLS_GUEST), under MACHINE_FILLER.
     *
     * @param serverName the server whose Docker runs the app's helpers (BorgBackups.serverOf)
     * @param handle     the machine's handle
     * @param folder     the machine's folder, its data disks and TPM devices as its daemon says them
     * @param name       the app's name, for the words of a refusal
     * @throws Violations naming why it is not filled whole, or which state file was not confirmed
     */
    public static void fillMachine(@NonNull Opened opened, int instanceId, @NonNull String serverName,
                                   @NonNull String handle, NativeSnapshotSupport.@NonNull GuestFolder folder,
                                   @NonNull String name) {
        BackupManifest.GuestEntry guest = Objects.requireNonNull(opened.manifest().guest(), "a machine's archive");
        BorgBackups.Repository repository = BorgBackups.repositoryOf(opened.storage(), serverName);
        // The most its images may hold once written: the room judged for them (RestoreCapacity), its reserve with it.
        List<String> arguments = new ArrayList<>(List.of("hohenheim-machine",
            BorgHelper.ARCHIVE_PREFIX + opened.archive(), String.valueOf(opened.guestEntries()),
            String.valueOf(Objects.requireNonNull(guest.rootLength(), "a machine's opened root image length")),
            String.valueOf(RestoreCapacity.withHeadroom(guest.imageBytes()))));
        arguments.addAll(guest.stateFiles());
        arguments.add("--");
        List<String> diskFolders = new ArrayList<>();
        for (int at = 0; at < guest.disks().size(); at++) {
            String diskFolder = folder.disks().get(guest.disks().get(at).device());
            if (diskFolder == null) {
                throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", GUEST)
                    .withArg("storage", repository.storage()).withArg("reason", Microcopy.literal("the machine has no"
                        + " data disk " + guest.disks().get(at).device() + " to put its image into")));
            }
            diskFolders.add(diskFolder);
            arguments.add(String.valueOf(at + 1));
        }
        BorgHelper.Outcome filled = extract(repository, serverName, GUEST, arguments,
            BorgHelper.Launch.fillingMachine(instanceId, handle, folder.folder(), diskFolders));
        Set<String> confirmed = new HashSet<>();
        for (String line : filled.output().split("\n")) {
            if (line.startsWith(STATE_CONFIRMED)) {
                confirmed.add(line.substring(STATE_CONFIRMED.length()).strip());
            }
        }
        for (String file : guest.stateFiles()) {
            if (!confirmed.contains(file)) {
                throw Violations.ofForm(words("borg_restore_machine_state_missing").withArg("name", name)
                    .withArg("storage", repository.storage()).withArg("file", file));
            }
        }
        if (lineOf(filled.output(), MACHINE_COUNTED) == null) {
            throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", GUEST)
                .withArg("storage", repository.storage()).withArg("reason",
                    Microcopy.literal("its count back could not be read, so it is not taken as whole")));
        }
    }

    /**
     * Runs one extract of {@code name} by a writing helper, in the repository's queue of readers.
     *
     * AIDEV-NOTE: Borg's warnings (exit 1, or 100 to 127 with modern codes) are no success for an extract: a file it
     * could not write as archived is missing or different, so the folder is refused with every line Borg warned
     * of, and what it wrote goes with the folder it was written into (InstanceVolumes.fillBeside).
     *
     * @return the helper's outcome, which ended well
     * @throws Violations naming the folder and why it is not fetched whole
     */
    private static BorgHelper.@NonNull Outcome extract(BorgBackups.@NonNull Repository repository,
                                                       @NonNull String serverName, @NonNull String name,
                                                       @NonNull List<String> arguments,
                                                       BorgHelper.@NonNull Launch launch) {
        String storageName = repository.storage();
        BorgHelper.Outcome extracted;
        try {
            extracted = BorgRuns.reading(repository.address(), () -> BorgHelper.run(serverName,
                repository.address(), repository.pinned(), repository.secrets(), arguments, launch, EXTRACT_WAIT));
        } catch (IOException notRun) {
            throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", name)
                .withArg("storage", storageName).withArg("reason", Microcopy.literal(Objects.requireNonNullElse(
                    repository.secrets().redact(notRun.getMessage()), ""))));
        }
        int exit = extracted.exitCode();
        if (!extracted.stopped() && !extracted.killedForMemory() && (exit == 1 || exit >= 100 && exit <= 127)) {
            throw Violations.ofForm(words("borg_restore_warned").withArg("folder", name)
                .withArg("storage", storageName).withArg("said", Microcopy.literal(warningsOf(extracted))));
        }
        if (exit != 0 || extracted.stopped() || extracted.killedForMemory()) {
            String readBack = readBack(extracted.errors());
            throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", name)
                .withArg("storage", storageName).withArg("reason", extracted.killedForMemory()
                    ? words("borg_backup_memory").withArg("setting", BorgHelper.memorySetting())
                    : readBack != null ? Microcopy.literal(readBack) : BorgBackups.failureWords(extracted)));
        }
        return extracted;
    }

    /** What the helper's script says a restore's rename was refused for ({@code hohenheim-refused: WHY PATH}). */
    private static final Map<String, String> REFUSALS = Map.of("mount-point", "borg_path_mount_point",
        "crosses", "borg_path_crosses", "taken", "borg_path_taken", "gone", "borg_path_present_gone");

    /** How long a swap's two renames may take in their helper. */
    private static final Duration SWAP_WAIT = Duration.ofMinutes(5);

    /** The state a swap left, as the helper's last line says it. */
    public enum Swap {
        /** The fetched entry stands at the path, the present one at its kept name. */
        SWAPPED,
        /** Nothing moved, or moved and put back. */
        UNCHANGED,
        /** The present one stands at its kept name and nothing at the path: it could not be put back. */
        KEPT_ASIDE,
        /** The helper ended without saying, or was lost sight of: any of the three may stand. */
        UNKNOWN
    }

    /**
     * One swap's end.
     *
     * @param state  the state the helper established
     * @param reason why it did not swap, null when it did
     */
    public record Swapped(@NonNull Swap state, @Nullable Microcopy reason) {
    }

    /**
     * Fetches one path of a backup into a new folder {@code into} at the root of the app's folder and renames it to
     * {@code at} there, all by a helper on the app's server binding that folder alone: it stands at {@code at} with its
     * backed-up owners (by number), modes and times, its entries counted back against the read list first, and
     * {@code into} is gone. What a fetch that failed wrote is removed with {@code into} by the helper.
     *
     * AIDEV-NOTE: the path is one the read list judged and holds ({@link BorgLists}): nothing of the archive reaches past
     * the bound folder, and the helper runs without the cache volume ({@code Launch.writing}). It reads the repository
     * in its reading turn, named and stoppable as a download is, so a writer that waits says so and a person can end
     * it. Only renames move the fetched entry (on one mount, never a copy), so owners, modes and times stay Borg's.
     *
     * @param path     the path as the backup's list shows it ({@code /data/<folder>/...})
     * @param folder   the app's folder it lies in, by name
     * @param hostPath that folder's place on the app's server
     * @param into     the new folder's name inside it
     * @param at       where it is put, inside the folder, its parent standing and its name free
     * @throws Violations naming why it was not put there, Borg's warnings among them, or that whether it was is not
     *                    known
     */
    public static void fetchPathTo(@NonNull Row backup, BorgLists.@NonNull Listed listed, @NonNull String path,
                                   int instanceId, @NonNull String serverName, @NonNull String folder,
                                   @NonNull String hostPath, @NonNull String into, @NonNull String at) {
        fetchPath(backup, listed, path, instanceId, serverName, folder, hostPath, into, "copy", at);
    }

    /**
     * Fetches one path of a backup into a new folder {@code into} at the root of the app's folder, as
     * {@link #fetchPathTo} does, and leaves it there for {@link #swapPath} once {@code present} is known to be
     * swapped by renames alone: no mount point, on the fetch's own mount. Refused in words otherwise, the fetched
     * entry removed, before anything of the app stopped.
     *
     * @param present the entry standing at the path now, inside the folder
     * @throws Violations naming why it was not fetched or cannot be swapped
     */
    public static void fetchPathBeside(@NonNull Row backup, BorgLists.@NonNull Listed listed, @NonNull String path,
                                       int instanceId, @NonNull String serverName, @NonNull String folder,
                                       @NonNull String hostPath, @NonNull String into, @NonNull String present) {
        fetchPath(backup, listed, path, instanceId, serverName, folder, hostPath, into, "beside", present);
    }

    private static void fetchPath(@NonNull Row backup, BorgLists.@NonNull Listed listed, @NonNull String path,
                                  int instanceId, @NonNull String serverName, @NonNull String folder,
                                  @NonNull String hostPath, @NonNull String into, @NonNull String mode,
                                  @NonNull String end) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(Objects.requireNonNull(storageOf(backup)),
            serverName);
        String archive = String.valueOf((Object) backup.get(InstanceBackupModel.REMOTE_KEY));
        String inside = path.substring(1);
        int strip = inside.split("/").length - 1;
        String bound = "/" + DATA + folder;
        List<String> arguments = List.of("hohenheim-fetch", BorgHelper.ARCHIVE_PREFIX + archive, inside,
            String.valueOf(strip), String.valueOf(listed.entriesOf(path)), bound + "/" + into, mode,
            bound + "/" + end);
        Microcopy what = words("borg_path_fetch_reader").withArg("path", path)
            .withArg("backup", InstanceBackupModel.title(backup));
        AtomicBoolean stopAsked = new AtomicBoolean();
        BorgHelper.Watch watch = new BorgHelper.Watch() {
            @Override
            public void said(@NonNull String line) {
            }

            @Override
            public boolean stopAsked() {
                return stopAsked.get();
            }
        };
        BorgHelper.Outcome fetched;
        try {
            fetched = BorgRuns.reading(repository.address(), what, (Integer) backup.get(InstanceBackupModel.ID),
                () -> stopAsked.set(true), () -> BorgHelper.run(serverName, repository.address(),
                    repository.pinned(), repository.secrets(), arguments,
                    BorgHelper.Launch.writing(instanceId, hostPath, bound), EXTRACT_WAIT, watch));
        } catch (IOException notFollowed) {
            Microcopy reason = Microcopy.literal(Objects.requireNonNullElse(
                repository.secrets().redact(notFollowed.getMessage()), ""));
            // A helper lost sight of may have renamed before it was ended: only a look says where a copy stands.
            if ("copy".equals(mode)) {
                throw Violations.ofForm(words("borg_path_put_unknown").withArg("path", path).withArg("at", end)
                    .withArg("folder", folder).withArg("reason", reason));
            }
            throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", path)
                .withArg("storage", repository.storage()).withArg("reason", reason));
        }
        int exit = fetched.exitCode();
        boolean done = lineOf(fetched.output(), "copy".equals(mode) ? "hohenheim-put: " : "hohenheim-fetched: ")
            != null;
        if (exit == 0 && done) {
            return;
        }
        Microcopy refusal = refusal(fetched.errors(), bound, folder);
        String readBack = readBack(fetched.errors());
        // Counted whole, then neither said put nor said refused: the rename may have run before the helper ended.
        if ("copy".equals(mode) && refusal == null && readBack == null
                && (exit == 0 || lineOf(fetched.output(), "hohenheim-counted") != null)) {
            throw Violations.ofForm(words("borg_path_put_unknown").withArg("path", path).withArg("at", end)
                .withArg("folder", folder)
                .withArg("reason", BorgBackups.failureWords(fetched)));
        }
        if (refusal != null) {
            throw Violations.ofForm(refusal);
        }
        if (!fetched.stopped() && !fetched.killedForMemory() && (exit == 1 || exit >= 100 && exit <= 127)) {
            throw Violations.ofForm(words("borg_restore_warned").withArg("folder", path)
                .withArg("storage", repository.storage()).withArg("said", Microcopy.literal(warningsOf(fetched))));
        }
        throw Violations.ofForm(words("borg_restore_not_fetched").withArg("folder", path)
            .withArg("storage", repository.storage()).withArg("reason", fetched.killedForMemory()
                ? words("borg_backup_memory").withArg("setting", BorgHelper.memorySetting())
                : readBack != null ? Microcopy.literal(readBack) : BorgBackups.failureWords(fetched)));
    }

    /**
     * Swaps a fetched entry into place by a helper binding the app's folder alone: {@code present} renamed to
     * {@code kept}, then {@code fetched} to {@code present}, and {@code kept} renamed back when that second rename
     * fails. Renames only, on one mount; the repository is not read, so it takes no turn there.
     *
     * @param present  the entry standing at the path, inside the folder
     * @param kept     the free name it is kept under, inside the folder
     * @param fetched  the fetched entry, inside the folder
     * @return the state the helper established, {@link Swap#UNKNOWN} when it established none
     */
    public static @NonNull Swapped swapPath(@NonNull Row backup, int instanceId, @NonNull String serverName,
                                            @NonNull String folder, @NonNull String hostPath,
                                            @NonNull String present, @NonNull String kept,
                                            @NonNull String fetched) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(Objects.requireNonNull(storageOf(backup)),
            serverName);
        String bound = "/" + DATA + folder;
        BorgHelper.Outcome swapped;
        try {
            swapped = BorgHelper.run(serverName, repository.address(), repository.pinned(), repository.secrets(),
                List.of("hohenheim-swap", bound + "/" + present, bound + "/" + kept, bound + "/" + fetched),
                BorgHelper.Launch.writing(instanceId, hostPath, bound), SWAP_WAIT);
        } catch (IOException notFollowed) {
            // A helper lost sight of after it started may have renamed: no state is established.
            return new Swapped(Swap.UNKNOWN, Microcopy.literal(Objects.requireNonNullElse(
                repository.secrets().redact(notFollowed.getMessage()), "")));
        }
        String state = null;
        for (String line : swapped.output().split("\n")) {
            if (line.strip().startsWith("hohenheim-swap: ")) {
                state = line.strip().substring("hohenheim-swap: ".length());
            }
        }
        Microcopy refusal = refusal(swapped.errors(), bound, folder);
        Microcopy reason = refusal != null ? refusal : Microcopy.literal(lastLine(swapped.errors()));
        if ("swapped".equals(state) && swapped.exitCode() == 0) {
            return new Swapped(Swap.SWAPPED, null);
        }
        if ("unchanged".equals(state)) {
            return new Swapped(Swap.UNCHANGED, reason);
        }
        if ("kept-aside".equals(state)) {
            return new Swapped(Swap.KEPT_ASIDE, reason);
        }
        return new Swapped(Swap.UNKNOWN, BorgBackups.failureWords(swapped));
    }

    /**
     * @return the refusal the helper's script said, in words naming the path inside its folder; null when it said
     *         none or one not known here (said then as the helper's own line)
     */
    private static @Nullable Microcopy refusal(@NonNull String errors, @NonNull String bound,
                                               @NonNull String folder) {
        String said = lineOf(errors, "hohenheim-refused: ");
        String[] parts = said == null ? new String[0] : said.split(" ", 2);
        String key = parts.length < 2 ? null : REFUSALS.get(parts[0]);
        if (key == null) {
            return null;
        }
        String path = parts[1].startsWith(bound + "/") ? parts[1].substring(bound.length() + 1) : parts[1];
        return words(key).withArg("path", path).withArg("folder", folder);
    }

    /** @return the rest of the last line of {@code text} that starts with {@code prefix}, null when none does */
    private static @Nullable String lineOf(@NonNull String text, @NonNull String prefix) {
        String said = null;
        for (String line : text.split("\n")) {
            if (line.strip().startsWith(prefix)) {
                said = line.strip().substring(prefix.length());
            }
        }
        return said;
    }

    private static @NonNull String lastLine(@NonNull String text) {
        String[] lines = text.strip().split("\n");
        return lines[lines.length - 1].strip();
    }

    /** @return the last lines Borg warned of, joined; masked already (BorgHelper.run) */
    private static @NonNull String warningsOf(BorgHelper.@NonNull Outcome outcome) {
        List<String> lines = new ArrayList<>();
        for (String line : BorgBackups.messagesOf(outcome.errors()).split("\n")) {
            if (!line.isBlank() && !line.strip().startsWith("hohenheim-")) {
                lines.add(line.strip());
            }
        }
        return String.join("; ", lines.subList(Math.max(0, lines.size() - 20), lines.size()));
    }

    /** @return the manifest an archive carries, read up to its limit and parsed strictly */
    private static @NonNull BackupManifest readManifest(BorgBackups.@NonNull Repository repository,
                                                        @NonNull String archive) {
        BorgHelper.Outcome read = read(repository, List.of("hohenheim-files", String.valueOf(MANIFEST_LIMIT),
            BackupManifest.BORG_MANIFEST_PATH, BorgHelper.ARCHIVE_PREFIX + archive), List.of(), Map.of(), 0);
        if (read.exitCode() != 0 || read.stopped()) {
            throw refused("borg_restore_unread", repository.storage(), archive, BorgBackups.failureWords(read));
        }
        Map<String, byte[]> files = filesOf(read.output());
        byte[] content = files.get(archive);
        if (content == null) {
            throw refused("borg_restore_manifest_refused", repository.storage(), archive,
                Microcopy.literal("no manifest of at most " + MANIFEST_LIMIT + " bytes"));
        }
        try {
            return BackupManifest.fromMap(new Dry().parse(new String(content, StandardCharsets.UTF_8)));
        } catch (IOException | RuntimeException unread) {
            throw refused("borg_restore_manifest_refused", repository.storage(), archive,
                Microcopy.literal("its manifest is not one this build reads"));
        }
    }

    /**
     * @return each archive's file as {@code hohenheim-files} printed it, by the archive's name; an archive whose file
     *         was absent or too large is left out
     */
    static @NonNull Map<String, byte[]> filesOf(@NonNull String output) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String line : output.split("\n")) {
            String[] parts = line.strip().split(" ", 3);
            if (parts.length == 3 && "hohenheim-file".equals(parts[0])) {
                try {
                    files.put(parts[1], Base64.getDecoder().decode(parts[2]));
                } catch (IllegalArgumentException unread) {
                    // A file cut off mid-way is no file.
                }
            }
        }
        return files;
    }

    /**
     * Refuses what a Borg archive's manifest may not say: a daemon volume or a disk (a Borg archive holds folders), a
     * folder held under another name than its own, a mount path that is not absolute or climbs, or more names than
     * any app has.
     */
    private static void requireSafe(@NonNull BackupManifest manifest, @NonNull String storage, @NonNull String archive) {
        String why = null;
        boolean guest = BackupManifest.PAYLOAD_BORG_GUEST.equals(manifest.payload());
        boolean dockerVolumes = BackupManifest.PAYLOAD_BORG_VOLUMES.equals(manifest.payload());
        String guestRefused = guest ? guestRefusal(manifest) : null;
        if (!guest && !dockerVolumes && !BackupManifest.PAYLOAD_BORG_ARCHIVE.equals(manifest.payload())) {
            why = "its payload is " + manifest.payload();
        } else if (guestRefused != null) {
            why = guestRefused;
        } else if (!manifest.disks().isEmpty() || dockerVolumes == manifest.volumes().isEmpty()) {
            why = dockerVolumes ? "it names no Docker volume, or disks" : "it names daemon volumes or disks";
        } else if (manifest.volumes().size() > MOST_DISKS) {
            why = "it names more Docker volumes than any app holds";
        } else if (manifest.hostVolumes().size() > MOST_NAMED || manifest.notKept().size() > MOST_NAMED
                || manifest.folders().size() > MOST_NAMED || manifest.profile() != null
                && (manifest.profile().variables().size() > MOST_NAMED * 4
                    || manifest.profile().files().size() > MOST_NAMED * 4)) {
            why = "it names more than any app holds";
        } else if (manifest.instanceName().length() > 200) {
            why = "its app's name is longer than any app's";
        }
        for (BackupManifest.VolumeEntry volume : manifest.volumes()) {
            String path = volume.containerPath();
            if (why == null && (!path.startsWith("/") || ("/" + path + "/").contains("/../")
                    || path.chars().anyMatch(Character::isISOControl))) {
                why = "Docker volume " + volume.name() + " mounts at " + path;
            }
        }
        Set<String> names = new LinkedHashSet<>();
        List<BackupManifest.VolumeDeclaration> declared = new ArrayList<>(manifest.notKept());
        if (manifest.application() != null) {
            // An application's own declarations name the same folders: checked as the folders are, each once.
            for (BackupManifest.VolumeDeclaration own : manifest.application().declarations()) {
                if (why == null && (!own.containerPath().startsWith("/")
                        || ("/" + own.containerPath() + "/").contains("/../"))) {
                    why = "folder " + own.name() + " mounts at " + own.containerPath();
                }
            }
        }
        for (BackupManifest.HostVolumeEntry volume : manifest.hostVolumes()) {
            declared.add(volume.declaration());
            if (why == null && !volume.payload().file().equals(volume.declaration().name())) {
                why = "folder " + volume.declaration().name() + " is held under another name";
            }
        }
        // A folder the app owns is held under its own plain name (BackupManifest.folderPayloadFrom checks the file's),
        // and that name becomes a folder's stored name and its place on a server: letters, digits, dot, dash and
        // underscore alone, as an app names one.
        Set<String> ownedNames = new LinkedHashSet<>();
        for (BackupManifest.FolderEntry owned : manifest.folders()) {
            if (why == null && (!owned.payload().file().equals(owned.name()) || !ownedNames.add(owned.name())
                    || !OWNED_NAME.matcher(owned.name()).matches())) {
                why = "folder " + owned.name() + " it owns is held under another name, named twice or not plainly";
            }
        }
        for (BackupManifest.VolumeDeclaration volume : declared) {
            String path = volume.containerPath();
            if (why == null && !names.add(volume.name())) {
                why = "folder " + volume.name() + " is named twice";
            }
            if (why == null && (!path.startsWith("/") || ("/" + path + "/").contains("/../")
                    || path.chars().anyMatch(Character::isISOControl))) {
                why = "folder " + volume.name() + " mounts at " + path;
            }
        }
        if (why != null) {
            throw refused("borg_restore_manifest_refused", storage, archive, Microcopy.literal(why));
        }
    }

    /** Runs one reading helper on this server against the repository, in the repository's queue of readers. */
    private static BorgHelper.@NonNull Outcome read(BorgBackups.@NonNull Repository repository,
                                                    @NonNull List<String> command, @NonNull List<String> paths,
                                                    @NonNull Map<String, Path> collect, long limit) {
        List<String> arguments = new ArrayList<>(command);
        arguments.addAll(paths);
        try {
            return BorgRuns.reading(repository.address(), () -> BorgHelper.run(repository.serverName(),
                repository.address(), repository.pinned(), repository.secrets(), arguments,
                BorgHelper.Launch.reading(collect, limit), BorgBackups.COMMAND_WAIT));
        } catch (IOException notRun) {
            throw Violations.ofForm(words("borg_restore_unread").withArg("storage", repository.storage())
                .withArg("archive", String.valueOf(command.size() > 1 ? command.get(command.size() - 1) : ""))
                .withArg("reason", Microcopy.literal(Objects.requireNonNullElse(repository.secrets().redact(
                    notRun.getMessage()), ""))));
        }
    }

    /** @return the read back's own line in what a helper said, null when it said none */
    private static @Nullable String readBack(@NonNull String errors) {
        return lineOf(errors, "hohenheim-read-back: ");
    }

    private static @Nullable Row storageOf(@NonNull Row backup) {
        Integer storageId = backup.get(InstanceBackupModel.TARGET_ID);
        return storageId == null ? null : Models.get(BackupTargetModel.class).findById(storageId);
    }

    private static @Nullable Object parse(@NonNull String json) {
        try {
            return json.isBlank() ? null : new Dry().parse(json.strip());
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static @NonNull Violations refused(@NonNull String key, @NonNull String storage, @NonNull String archive,
                                               @Nullable Microcopy reason) {
        Microcopy said = words(key).withArg("storage", storage).withArg("archive", archive);
        return Violations.ofForm(reason == null ? said : said.withArg("reason", reason));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }
}
