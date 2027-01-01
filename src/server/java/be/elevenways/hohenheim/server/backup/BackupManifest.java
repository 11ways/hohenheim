package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.server.instance.InsideFolders;
import org.checkerframework.checker.nullness.qual.NonNull;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.orm.model.Schema;

/**
 * The versioned manifest every instance backup carries: everything a restore needs to
 * rebuild the instance as a NEW record -- kind, the RAW stored settings map, resolved
 * image identity, ownership subjects, port semantics, the checksummed volume inventory
 * and (from {@link #FORMAT_VERSION} 2) the {@link InstanceProfile}: the control-plane
 * rows and columns the settings map cannot carry.
 *
 * AIDEV-NOTE: {@code settings} is the instance's RAW stored map, deliberately NOT the
 * deploy-time merge {@code InstanceVariables.applyToSettings} produces. Variable values
 * ride the profile's own inventory; baking them into the settings map too would give one
 * value two authorities in the archive, and a restore would then have to decide which of
 * them wins. Secret variable values DO travel (in the profile, in plaintext) -- that is
 * why the archive is encrypted whole, and the reason no second encryption path exists
 * here: nothing in this manifest is ever written outside a {@code .hib}.
 *
 * @param version           manifest format version (this build reads 1..{@link #FORMAT_VERSION})
 * @param created           ISO instant of the capture
 * @param controllerVersion the controller build that wrote it
 * @param instanceName      the source instance's name
 * @param kind              the instance kind token ({@code hohenheim:docker_container})
 * @param payload           how the payload entries unpack ({@link #PAYLOAD_VOLUME_TARS}
 *                          or {@link #PAYLOAD_INSTANCE_EXPORT})
 * @param settings          the instance's RAW stored settings map
 * @param imageReference    the image reference the workload ran, null for one created from no image (installed
 *                          from media; a blank reference in an older manifest reads the same)
 * @param imageId           the daemon's immutable image id, when known
 * @param installMedia      the install media (ISO volume names) in the workload's drives at capture: an import
 *                          needs each of them on its destination host; empty in an older manifest
 * @param extraNics         the extra network interfaces (device names) the workload had at capture: their import
 *                          needs this controller's extra-NIC bridge on the destination; null in an older manifest,
 *                          which says nothing about them (see {@link #mayCarryExtraNics})
 * @param ownership         the packed manage-subject set at capture time (informational:
 *                          restore-to-new charges the RESTORING actor's owner derivation)
 * @param containerPort     the declared container port, or null
 * @param portProtocol      the port's protocol ({@code tcp}; UDP arrives with pre-allocation)
 * @param volumes           per-volume payload inventory with plaintext checksums
 * @param disks             the data disks the workload's definition attached at capture, each with its own payload
 *                          (the daemon's volume export); empty in an older manifest, whose export only names them
 * @param hostVolumes       the instance's declared host-directory volumes, each with its contents; empty in an older
 *                          manifest (none captured) and in an application's, whose own declarations carry them
 * @param profile           the control-plane profile, or null for a version-1 manifest --
 *                          which DECLARES NOTHING about templates, variables or config
 *                          files rather than declaring them absent
 * @param folders           the folders the app owns (SandboxFolders), each with its contents and uses; empty in an
 *                          older manifest and for an app that owns none, which writes no {@code folders} entry at all
 * @param moved             what a move between servers carries beside the app (its code, its sites with their
 *                          addresses and certificates), null in every backup
 * @param notKept           the declarations of the folders that are not kept (InstanceVolumes.kept), none of their
 *                          files: a restore or a move makes them again empty; empty in an older manifest
 */
public record BackupManifest(int version,
                             @NonNull String created,
                             @NonNull String controllerVersion,
                             @NonNull String instanceName,
                             @NonNull String kind,
                             @NonNull String payload,
                             @NonNull Map<String, Object> settings,
                             @Nullable String imageReference,
                             @Nullable String imageId,
                             @NonNull List<String> installMedia,
                             @Nullable List<String> extraNics,
                             @NonNull String ownership,
                             @Nullable Integer containerPort,
                             @NonNull String portProtocol,
                             @NonNull List<VolumeEntry> volumes,
                             @NonNull List<DiskEntry> disks,
                             @NonNull List<HostVolumeEntry> hostVolumes,
                             @Nullable InstanceProfile profile,
                             @Nullable ApplicationEntry application,
                             @NonNull List<FolderEntry> folders,
                             @Nullable Map<String, Object> moved,
                             @NonNull List<VolumeDeclaration> notKept,
                             @Nullable GuestEntry guest, @NonNull List<WriteOnceEntry> writeOnce) {

    /**
     * A backup's manifest, carrying nothing of a move.
     *
     * AIDEV-NOTE: the move's part rides the same format version: a backup never carries it, and only the server a
     * move lands on reads an archive that does (both run one build: a link refuses another version).
     */
    public BackupManifest(int version, @NonNull String created, @NonNull String controllerVersion,
                          @NonNull String instanceName, @NonNull String kind, @NonNull String payload,
                          @NonNull Map<String, Object> settings, @Nullable String imageReference,
                          @Nullable String imageId, @NonNull List<String> installMedia,
                          @Nullable List<String> extraNics, @NonNull String ownership,
                          @Nullable Integer containerPort, @NonNull String portProtocol,
                          @NonNull List<VolumeEntry> volumes, @NonNull List<DiskEntry> disks,
                          @NonNull List<HostVolumeEntry> hostVolumes, @Nullable InstanceProfile profile,
                          @Nullable ApplicationEntry application) {
        this(version, created, controllerVersion, instanceName, kind, payload, settings, imageReference, imageId,
            installMedia, extraNics, ownership, containerPort, portProtocol, volumes, disks, hostVolumes, profile,
            application, List.of(), null, List.of(), null, List.of());
    }

    /** @return this manifest carrying a move's part */
    public @NonNull BackupManifest withMoved(@NonNull Map<String, Object> carried) {
        return new BackupManifest(this.version, this.created, this.controllerVersion, this.instanceName, this.kind,
            this.payload, this.settings, this.imageReference, this.imageId, this.installMedia, this.extraNics,
            this.ownership, this.containerPort, this.portProtocol, this.volumes, this.disks, this.hostVolumes,
            this.profile, this.application, this.folders, carried, this.notKept, this.guest, this.writeOnce);
    }

    /** @return this manifest carrying these payloads, its folders aside ({@link #withFolders}) */
    public @NonNull BackupManifest withPayloads(@NonNull List<VolumeEntry> captured, @NonNull List<DiskEntry> exported,
                                                @NonNull List<HostVolumeEntry> held) {
        return new BackupManifest(this.version, this.created, this.controllerVersion, this.instanceName, this.kind,
            this.payload, this.settings, this.imageReference, this.imageId, this.installMedia, this.extraNics,
            this.ownership, this.containerPort, this.portProtocol, List.copyOf(captured), List.copyOf(exported),
            List.copyOf(held), this.profile, this.application, this.folders, this.moved, this.notKept, this.guest, this.writeOnce);
    }

    /** @return this manifest carrying the folders its app owns, written as {@link #VERSION_FOLDERS} when it holds any */
    public @NonNull BackupManifest withFolders(@NonNull List<FolderEntry> owned) {
        return new BackupManifest(owned.isEmpty() ? this.version : Math.max(this.version, VERSION_FOLDERS),
            this.created, this.controllerVersion, this.instanceName, this.kind,
            this.payload, this.settings, this.imageReference, this.imageId, this.installMedia, this.extraNics,
            this.ownership, this.containerPort, this.portProtocol, this.volumes, this.disks, this.hostVolumes,
            this.profile, this.application, List.copyOf(owned), this.moved, this.notKept, this.guest, this.writeOnce);
    }

    /**
     * This manifest carrying the declarations of the folders that are not kept.
     *
     * AIDEV-NOTE: {@code not_kept_volumes} rides the format a backup is written as, as {@code moved} does: a build
     * before it ignores the entry and restores the app without those empty folders, never anything of their files,
     * which the archive never held. Between linked servers both run one build (a link refuses another version).
     */
    public @NonNull BackupManifest withNotKept(@NonNull List<VolumeDeclaration> declared) {
        return new BackupManifest(this.version, this.created, this.controllerVersion, this.instanceName, this.kind,
            this.payload, this.settings, this.imageReference, this.imageId, this.installMedia, this.extraNics,
            this.ownership, this.containerPort, this.portProtocol, this.volumes, this.disks, this.hostVolumes,
            this.profile, this.application, this.folders, this.moved, List.copyOf(declared), this.guest,
            this.writeOnce);
    }

    /**
     * This manifest naming the lists of the folders whose files never change, each complete in the same storage.
     *
     * AIDEV-NOTE: written as {@link #VERSION_WRITE_ONCE}, so an older build refuses the archive: it would restore the
     * app without those files and say nothing.
     */
    public @NonNull BackupManifest withWriteOnce(@NonNull List<WriteOnceEntry> listed) {
        return new BackupManifest(listed.isEmpty() ? this.version : VERSION_WRITE_ONCE, this.created,
            this.controllerVersion, this.instanceName, this.kind, this.payload, this.settings, this.imageReference,
            this.imageId, this.installMedia, this.extraNics, this.ownership, this.containerPort, this.portProtocol,
            this.volumes, this.disks, this.hostVolumes, this.profile, this.application, this.folders, this.moved,
            this.notKept, this.guest, List.copyOf(listed));
    }

    /**
     * A folder whose files never change, kept beside the archive as a list of files (FileSets).
     *
     * @param listKey the list's key in the archive's own storage
     * @param listSha the checksum of the stored list
     */
    public record WriteOnceEntry(@NonNull VolumeDeclaration declaration, @NonNull String listKey,
                                 @NonNull String listSha, int files, long bytes) {
    }

    /** @return what the folders whose files never change hold together */
    public long writeOnceBytes() {
        return this.writeOnce.stream().mapToLong(WriteOnceEntry::bytes).reduce(0L, Math::addExact);
    }

    /** @return this manifest carrying a guest held whole ({@link #PAYLOAD_BORG_GUEST}) */
    public @NonNull BackupManifest withGuest(@NonNull GuestEntry held) {
        return new BackupManifest(this.version, this.created, this.controllerVersion, this.instanceName, this.kind,
            this.payload, this.settings, this.imageReference, this.imageId, this.installMedia, this.extraNics,
            this.ownership, this.containerPort, this.portProtocol, this.volumes, this.disks, this.hostVolumes,
            this.profile, this.application, this.folders, this.moved, this.notKept, held, this.writeOnce);
    }

    /** The key of a move's part listing the files it carries beside the app, each as {@link #movedPayload} says it. */
    public static final String MOVED_PAYLOADS = "payloads";

    /**
     * @return the files a move's part carries beside the app (its databases' dumps), each checked as every payload
     *         is; empty in every backup
     * @throws IOException for a listed file the part does not name with its checksum and size
     */
    public @NonNull List<PayloadEntry> movedPayloads() throws IOException {
        if (this.moved == null || !(this.moved.get(MOVED_PAYLOADS) instanceof List<?> listed)) {
            return List.of();
        }
        List<PayloadEntry> payloads = new ArrayList<>();
        for (Object item : listed) {
            if (!(item instanceof Map<?, ?> entry) || !(entry.get("file") instanceof String file)
                    || !(entry.get("sha256") instanceof String sha256) || !(entry.get("size") instanceof Number size)
                    || file.isBlank() || file.contains("/") || file.contains("..")) {
                throw new IOException("A move's part lists a payload it does not name with its checksum and size");
            }
            payloads.add(new PayloadEntry(file, sha256, size.longValue()));
        }
        return payloads;
    }

    /** @return the payload as a move's part lists it under {@link #MOVED_PAYLOADS} */
    public static @NonNull Map<String, Object> movedPayload(@NonNull PayloadEntry payload) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("file", payload.file());
        entry.put("sha256", payload.sha256());
        entry.put("size", payload.size());
        return entry;
    }

    /** The newest manifest format this build writes ({@link #withFolders} says when); it reads every version down to 1. */
    public static final int FORMAT_VERSION = 6;

    /** The first format that may name {@link #writeOnce} lists. */
    public static final int VERSION_WRITE_ONCE = 6;

    /** The first format that may carry {@link #folders}: an older build refuses such an archive rather than drop them. */
    public static final int VERSION_FOLDERS = 5;

    /** The format a backup is written as when it carries no folder: the newest one a build before folders reads. */
    public static final int VERSION_WITHOUT_FOLDERS = 4;

    /** @return the format a backup is written as: {@link #VERSION_FOLDERS} when it carries any of the app's folders */
    public static int writtenAs(boolean carriesFolders) {
        return carriesFolders ? VERSION_FOLDERS : VERSION_WITHOUT_FOLDERS;
    }

    // AIDEV-NOTE: the bump to 5 carries the app's own folders, and only an archive that carries some is written as 5
    // ({@link #withFolders}): one without any is written as 4, byte for byte the shape it had, so a build that reads
    // 1..4 (a rollback, a server not updated yet that a move or restore lands on) still reads every backup of an app
    // owning no folder. An archive WITH folders is refused whole by such a build, never restored with them left out.

    /** The first format: no {@link InstanceProfile} (see {@link #profile()}). */
    public static final int VERSION_WITHOUT_PROFILE = 1;

    /** The first format whose settings read a git source's absent auto_deploy as on; older ones meant off. */
    public static final int VERSION_AUTO_DEPLOY_ON = 4;

    // AIDEV-NOTE: the bump to 4 carries no new field, only a new MEANING of silence (a git source
    // without a stored auto_deploy now deploys on push; before, it read off). A restore of an older manifest therefore
    // stores the off it meant (restoredSettings), the archive-side twin of M011's keepStoredSourcesManual; the
    // version, never the capture date, says which reading applies.

    // AIDEV-NOTE: the bump to 2 is deliberate and the alternative (keep 1, treat the
    // additions as optional) was rejected for ONE reason: with the version left at 1 an
    // empty variable inventory is ambiguous -- "the source had no variables" and "this
    // archive predates the inventory" read identically, and a restore that cannot tell
    // them apart cannot report honestly which of the two it just did. That ambiguity is
    // the same silent-degradation shape the inventory exists to remove. The version is
    // therefore what says whether SILENCE MEANS ANYTHING. Reading stays backward
    // compatible on purpose (fromMap accepts 1..FORMAT_VERSION): live installations hold
    // v1 archives, and a v1 restore must degrade loudly, never fail obscurely.

    // AIDEV-NOTE: payload-kind is its OWN manifest fact, written by the capture seam
    // and dispatched on by restore -- never derived from instance.kind. One authority
    // per fact: `kind` answers "which driver runs this instance", `payload` answers
    // "which capability seam unpacks these bytes"; deriving one from the other would
    // make the kind a second authority over payload interpretation, and a future kind
    // reusing an existing payload shape would then need a mapping table nobody owns.
    // An unknown payload value is a whole-archive refusal, never a guess.

    /** {@link #payload()}: one checksummed tar PER LOGICAL VOLUME (the Docker lane). */
    public static final String PAYLOAD_VOLUME_TARS = "volume_tars";

    /**
     * {@link #payload()}: ONE whole-instance export tarball produced by the source
     * driver's {@code NativeSnapshotSupport}, listed as the single inventory entry.
     */
    public static final String PAYLOAD_INSTANCE_EXPORT = "instance_export";

    /**
     * {@link #payload()}: one Borg archive holding the app's folders as files ({@code data/<folder>/..},
     * {@code shared/<folder>/..}) beside this manifest and its program file ({@code hohenheim/..}); each folder's
     * payload entry names its folder, its checksum empty (Borg checks every chunk itself) and its size the bytes it
     * held, none where its storage could not say: a restore sizes each folder by Borg's own list (BorgRestores.open).
     */
    public static final String PAYLOAD_BORG_ARCHIVE = "borg_archive";

    /** Where a Borg archive holds this manifest. */
    public static final String BORG_MANIFEST_PATH = "hohenheim/manifest.json";

    /**
     * {@link #payload()}: one Borg archive holding a whole guest as the files of its held snapshot
     * ({@code guest/..}, each data disk's at {@code disks/<position>/..}), its kept folders as
     * {@link #PAYLOAD_BORG_ARCHIVE} holds them, and this manifest, whose {@link #guest()} says what was held.
     */
    public static final String PAYLOAD_BORG_GUEST = "borg_guest";

    /**
     * {@link #payload()}: one Borg archive holding a container's Docker volumes, each read by its daemon name while the
     * app stood stopped, at {@code volumes/<position>/..}, its kept folders as {@link #PAYLOAD_BORG_ARCHIVE} holds them,
     * and this manifest. Each volume entry names its logical volume, its path inside the container and its position as
     * its file; its checksum is empty (Borg checks every chunk itself) and its size -1: Borg counts it, nothing here.
     */
    public static final String PAYLOAD_BORG_VOLUMES = "borg_volumes";

    /** The key {@link #payload()} is written under, in the manifest's instance section and in a backup's summary. */
    public static final String PAYLOAD_KEY = "payload";

    /**
     * A guest held whole for a Borg archive.
     *
     * @param type       {@link #TYPE_CONTAINER} or {@link #TYPE_MACHINE}
     * @param pool       the pool its root disk lay in
     * @param poolDriver that pool's driver
     * @param rootDiskGb the root disk size it declared, null for none
     * @param idmap      its {@code volatile.last_state.idmap} as read at the hold, null where it had none
     * @param disks      its data disks in archive position order ({@code disks/1} first)
     * @param rootBytes  a machine's root disk image's size as its daemon declared it before the hold, null for a
     *                   system container
     * @param chunker    Borg's {@code --chunker-params} the archive was made with, null for Borg's default
     * @param stateFiles a machine's firmware variables and TPM state files below {@code guest/}, each found in the
     *                   hold before Borg read it; none for a system container or a machine that never ran
     * @param written    per disk image of a machine ({@link IncusDefinitions#ROOT_DEVICE} for its root, then each data
     *                   disk's device), the bytes a sparse restore of it writes as read in the hold; null when the
     *                   archive does not say them (a container's, a machine's made before or not measured)
     * @param lengths    per disk image named in {@link #written}, its file's length in the hold, which may exceed its
     *                   declared size (an image larger than the root size it was made with); null in an archive that
     *                   does not say them. An opened archive's are the lengths Borg lists (BorgRestores.open).
     */
    public record GuestEntry(@NonNull String type, @NonNull String pool, @NonNull String poolDriver,
                             @Nullable Integer rootDiskGb, @Nullable String idmap, @NonNull List<GuestDisk> disks,
                             @Nullable Long rootBytes, @Nullable String chunker, @NonNull List<String> stateFiles,
                             @Nullable Map<String, Long> written, @Nullable Map<String, Long> lengths) {

        /** {@link #type()} of a system container. */
        public static final String TYPE_CONTAINER = "container";

        /** {@link #type()} of a virtual machine. */
        public static final String TYPE_MACHINE = "machine";

        /** @return this guest with its images' lengths as {@code measured} says them */
        public @NonNull GuestEntry withLengths(@NonNull Map<String, Long> measured) {
            return new GuestEntry(this.type, this.pool, this.poolDriver, this.rootDiskGb, this.idmap, this.disks,
                this.rootBytes, this.chunker, this.stateFiles, this.written, Map.copyOf(measured));
        }

        /** @return the length of a machine's root image, null where it is not known */
        public @Nullable Long rootLength() {
            return this.lengths == null ? null : this.lengths.get(IncusDefinitions.ROOT_DEVICE);
        }

        /**
         * The bytes a restore of the guest writes into its pool, its images counted at what they write where the
         * archive says so and at their length (a data disk's not known: its declared size) otherwise.
         *
         * AIDEV-NOTE: {@code listed} (Borg's list of {@code guest/}) counts root.img at its LENGTH and no data disk
         * (they lie under {@code disks/}); with {@link #written} root.img's length is taken out and every image's
         * written bytes put in. Never its declared size: an image may be longer (run 291, a Windows template of
         * 24 GiB under a 10 GiB root, 15 GB of phantom need). The written figure is untrusted: parsing bounds each by
         * its recorded length, the open by the length Borg lists, and the fill stops once its images hold more than
         * the room judged from it (hohenheim-machine's BUDGET).
         *
         * @param listed the bytes Borg lists under {@code guest/}
         */
        public long restoreBytes(long listed) {
            Long root = rootLength();
            if (this.written == null || root == null) {
                // Its data disks lie under disks/, which Borg's list of guest/ leaves out: each at its length.
                long bytes = listed;
                for (GuestDisk disk : this.disks) {
                    bytes = Math.addExact(bytes, diskLength(disk));
                }
                return bytes;
            }
            long bytes = Math.max(0, listed - root);
            for (long image : this.written.values()) {
                bytes = Math.addExact(bytes, image);
            }
            return bytes;
        }

        /** @return the most bytes the fill's images may hold: what they write, or their lengths as known */
        public long imageBytes() {
            long bytes = 0;
            if (this.written != null) {
                for (long image : this.written.values()) {
                    bytes = Math.addExact(bytes, image);
                }
                return bytes;
            }
            Long root = rootLength();
            bytes = root != null ? root : this.rootBytes == null ? 0 : this.rootBytes;
            for (GuestDisk disk : this.disks) {
                bytes = Math.addExact(bytes, diskLength(disk));
            }
            return bytes;
        }

        /** @return a data disk image's length as known, else its declared size in bytes (0 for none) */
        private long diskLength(@NonNull GuestDisk disk) {
            Long length = this.lengths == null ? null : this.lengths.get(disk.device());
            return length != null ? length : disk.sizeGb() == null ? 0 : ByteUnit.GIGABYTE.bytes(disk.sizeGb());
        }
    }

    /**
     * One data disk of a held guest; its files lie at {@code disks/<its position>} of the archive, never at a path
     * named by its device.
     *
     * @param device  its device name in the guest's definition
     * @param sizeGb  the size its volume declared, null for none
     */
    public record GuestDisk(@NonNull String device, @Nullable Integer sizeGb) {
    }

    /** One captured volume payload: archive entry {@code volumes/<name>.tar}. */
    public record VolumeEntry(@NonNull String name, @NonNull String containerPath,
                              @NonNull String file, @NonNull String sha256, long size) {}

    /**
     * Files accompanying an application, inside the SAME encrypted archive as its data.
     *
     * @param size the bytes it holds; null only for a Borg archive's folder whose storage could not say
     */
    public record PayloadEntry(@NonNull String file, @NonNull String sha256, @Nullable Long size) {}

    /**
     * One data disk the instance export names by device: the daemon's own export of the volume behind it, archive
     * entry {@code disks/<file>}, which a restore lands as a new volume the imported device is pointed at.
     *
     * AIDEV-NOTE: a separate inventory from {@link #volumes}, never extra volume entries: a volume entry is a
     * payload the lane restores INTO the workload (a Docker volume, the whole instance), a disk is a device the
     * import re-points, and the capacity check counts it at its declared size, not at its compressed archive.
     *
     * @param device the device name in the exported definition
     * @param sizeGb the volume's declared size, what the restored volume claims on its host
     */
    public record DiskEntry(@NonNull String device, int sizeGb, @NonNull PayloadEntry payload) {}

    /**
     * One declared host-directory volume (the {@code instance_volumes} row) and its contents, archive entry
     * {@code host-volumes/<file>}: a restore declares it on the new record and unpacks it onto that host's volume
     * storage before the workload lands.
     *
     * AIDEV-NOTE: its own inventory rather than a {@link VolumeEntry}: a volume entry is restored INTO the workload
     * through its driver, while a host volume lives beside the workload on the host's volume storage, which is what
     * lets one capture serve both drivers and both payload kinds (decided round r2r).
     */
    public record HostVolumeEntry(@NonNull VolumeDeclaration declaration, @NonNull PayloadEntry payload) {}

    /**
     * One folder the app owns ({@code SharedFolderModel.OWNER_APP_ID}) and its contents, archive entry
     * {@code folders/<file>}: read from a read-only snapshot while its computers ran, put back by a restore in place of
     * the app, never by a restore as a new app.
     *
     * @param name       the app's own name for it, without the part its stored name keeps it the app's by
     * @param quotaBytes its size limit, null for none; a manifest giving one that is not positive is refused
     * @param group      the group its machine handed it, which a folder made again asks back so its files keep theirs;
     *                   null when unknown
     * @param uses       its uses by the app's computers at the capture, taken away ones left out
     * @param usedBytes  what the folder held at the capture as its storage counts it against the size limit, null
     *                   where the storage could not say; a restore judges the size limit it lands in by it
     */
    public record FolderEntry(@NonNull String name, @Nullable Long quotaBytes, @Nullable Integer group,
                              @NonNull List<FolderUse> uses, @NonNull PayloadEntry payload,
                              @Nullable Long usedBytes) {

        /**
         * @return what the folder needs of the size limit it is put back into: its counted bytes, else its payload's,
         *         null when neither is known
         */
        public @Nullable Long heldBytes() {
            return this.usedBytes != null ? this.usedBytes : this.payload.size();
        }
    }

    /** One use of an owned folder: the computer by its name, where it mounts the folder and whether it writes there. */
    public record FolderUse(@NonNull String computer, @NonNull String path, boolean writes) {}

    /**
     * Stable runtime catalog identity and the immutable source/image needed after host loss.
     *
     * AIDEV-NOTE: {@code artifact} is null, and {@code commit} names the commit the image was built of, only in a
     * move's archive of an app built from its repository: a backup refuses such an app (InstanceBackups.sourceRefusal),
     * and a move carries the serving release's image instead of an uploaded file. Linked servers run one build, so no
     * format version says it. {@code recipe} is the digest of the recipe the runtime image under it was built from,
     * null in an archive of before 2026-12-24, which does not tell.
     */
    public record ApplicationEntry(@Nullable Map<String, Object> runtimeImage,
                                   @Nullable PayloadEntry artifact,
                                   @NonNull PayloadEntry image,
                                   @NonNull List<VolumeDeclaration> declarations,
                                   @Nullable String commit,
                                   @Nullable String recipe) {

        /** @return the payload files it carries: the artifact when it has one, then the image */
        public @NonNull List<PayloadEntry> payloads() {
            return this.artifact == null ? List.of(this.image) : List.of(this.artifact, this.image);
        }
    }

    /**
     * One volume as its owner declared it.
     *
     * @param inPlace whether its files are overwritten in place, absent (false) in a manifest written before the mark
     * @param managed whether Hohenheim alone writes it, absent (false) in a manifest written before the mark
     * @param area    the storage area it lay on, by the name a server carries it under (StorageAreas.carriedName);
     *                absent (null) in a manifest written before 2026-12-17 or of a folder whose owner was on no server
     * @param inside  the folders inside one whose files never change that are left out or do change, absent (none) in a
     *                manifest of a folder that names none
     */
    public record VolumeDeclaration(@NonNull String name, @NonNull String containerPath,
                                    @Nullable Long quotaBytes, boolean exclusive, boolean inPlace, boolean managed,
                                    @Nullable String area, @NonNull InsideFolders inside) {

        /** A declaration that names no folder inside it. */
        public VolumeDeclaration(@NonNull String name, @NonNull String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive, boolean inPlace, boolean managed, @Nullable String area) {
            this(name, containerPath, quotaBytes, exclusive, inPlace, managed, area, InsideFolders.NONE);
        }

        /** A declaration whose files are copied on write. */
        public VolumeDeclaration(@NonNull String name, @NonNull String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive) {
            this(name, containerPath, quotaBytes, exclusive, false, false);
        }

        /** A declaration that names no area. */
        public VolumeDeclaration(@NonNull String name, @NonNull String containerPath, @Nullable Long quotaBytes,
                                 boolean exclusive, boolean inPlace, boolean managed) {
            this(name, containerPath, quotaBytes, exclusive, inPlace, managed, null);
        }
    }

    /**
     * The template the source instance was created from, as the SOURCE controller knew
     * it. The name travels beside the id because an archive is portable: on another
     * controller that id names a different template, and a restore that re-bound by id
     * alone would silently attach the instance to an unrelated catalog entry.
     *
     * @param version the template's operator-bumped catalog version at capture time
     */
    public record TemplateRef(int id, @NonNull String name, int version) {}

    /**
     * One captured {@code instance_variables} row ({@code kind} = plain or secret).
     *
     * @param delivery how it reaches the app (VariableDelivery's token), null for its environment
     */
    public record VariableEntry(@NonNull String key, @NonNull String kind,
                                @NonNull String value, @Nullable String delivery) {

        /** A row its app's environment takes. */
        public VariableEntry(@NonNull String key, @NonNull String kind, @NonNull String value) {
            this(key, kind, value, null);
        }
    }

    /**
     * One captured {@code instance_files} row.
     *
     * @param generatedBy the system that authored it, or null when hand-authored; a
     *                    generated row belongs to its DECLARING record and is reported
     *                    as unrestorable rather than re-created without attribution
     */
    public record FileEntry(@NonNull String containerPath, @NonNull String content,
                            @NonNull String mode, @Nullable String generatedBy) {}

    /**
     * The control-plane facts BESIDE the settings map: the template binding, the crash
     * policy, the groupings named for the record, and the table-backed variable and
     * config-file rows. Everything here is dropped on the floor by a restore that only
     * writes name/kind/settings/host.
     *
     * @param environmentName   informational: restore-to-new charges the RESTORING actor,
     *                          so the project grouping cannot be re-established
     * @param backupTargetName  the source's backup destination, re-bound BY NAME
     * @param runtimeImage      the runtime image the record names, as its identity (re-bound by name, like an
     *                          application's); null when it names none, for an application (whose own entry carries
     *                          it) and in an older manifest
     * @param imageAppName      the app a container took its image from, by name: a restore to a NEW record is refused
     *                          with it, since a copy would be a second container of that app; null when it took none,
     *                          and in an older manifest
     */
    public record InstanceProfile(@Nullable TemplateRef template,
                                  @NonNull String crashPolicy,
                                  @Nullable String environmentName,
                                  @Nullable String backupTargetName,
                                  @NonNull List<VariableEntry> variables,
                                  @NonNull List<FileEntry> files,
                                  @Nullable Map<String, Object> runtimeImage,
                                  @Nullable String imageAppName) {}

    /**
     * The settings map a restore stores: a git source in a manifest older than {@link #VERSION_AUTO_DEPLOY_ON} whose
     * auto_deploy is not a stored boolean keeps the off that manifest meant.
     *
     * @param kindSchema the restored kind's settings schema, or null when the kind declares none
     */
    public @NonNull Map<String, Object> restoredSettings(@Nullable Schema kindSchema) {
        if (this.version >= VERSION_AUTO_DEPLOY_ON || kindSchema == null
                || kindSchema.getField(GitSourceSchema.AUTO_DEPLOY) == null
                || this.settings.get(GitSourceSchema.AUTO_DEPLOY) instanceof Boolean) {
            return this.settings;
        }
        Map<String, Object> restored = new LinkedHashMap<>(this.settings);
        restored.put(GitSourceSchema.AUTO_DEPLOY, false);
        return restored;
    }

    /** Total plaintext payload bytes (the capacity check's input). */
    public long totalVolumeBytes() {
        long total = 0;
        for (VolumeEntry volume : this.volumes) {
            total += volume.size();
        }
        return total;
    }

    /**
     * Whether the export may carry an extra network interface, so its import needs this controller's extra-NIC bridge
     * on the destination first.
     *
     * AIDEV-NOTE: an older manifest names no interfaces at all, and its silence is read as "maybe": the bridge it then
     * ensures is released with the restored instance's destroy, while guessing "none" fails the import on a host
     * without the bridge ("Failed to load network hhx-...: Network not found").
     */
    public boolean mayCarryExtraNics() {
        return this.extraNics == null || !this.extraNics.isEmpty();
    }

    /** What the restored data disks claim on their host: each volume at its declared size. */
    public long totalDiskBytes() {
        long total = 0;
        for (DiskEntry disk : this.disks) {
            total = Math.addExact(total, NativeSnapshotSupport.ExportedDisk.claimedBytes(disk.sizeGb()));
        }
        return total;
    }

    /** @return what the restored host volumes write onto the destination's volume storage, null when one is unknown */
    public @Nullable Long totalHostVolumeBytes() {
        long total = 0;
        for (HostVolumeEntry volume : this.hostVolumes) {
            if (volume.payload().size() == null) {
                return null;
            }
            total = Math.addExact(total, volume.payload().size());
        }
        return total;
    }

    /** @return what the owned folders' payloads hold together, null when one is unknown */
    public @Nullable Long totalFolderBytes() {
        long total = 0;
        for (FolderEntry folder : this.folders) {
            if (folder.payload().size() == null) {
                return null;
            }
            total = Math.addExact(total, folder.payload().size());
        }
        return total;
    }

    /**
     * Whether the restored app lands folders on its host: its host volumes, or a container's volume tars, which land
     * on folders as named volumes once did; a whole-machine export lands in the daemon's pool, never a folder.
     */
    public boolean landsFolders() {
        return !this.hostVolumes.isEmpty() || (!this.volumes.isEmpty() && !PAYLOAD_INSTANCE_EXPORT.equals(this.payload));
    }

    /** Serialize to the map DRY writes into {@code manifest.dry}. */
    public @NonNull Map<String, Object> toMap() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", this.version);
        root.put("created", this.created);
        root.put("controller_version", this.controllerVersion);
        Map<String, Object> instance = new LinkedHashMap<>();
        instance.put("name", this.instanceName);
        instance.put("kind", this.kind);
        instance.put(PAYLOAD_KEY, this.payload);
        instance.put("settings", this.settings);
        instance.put("image_reference", this.imageReference);
        instance.put("image_id", this.imageId);
        instance.put("install_media", this.installMedia);
        if (this.extraNics != null) {
            instance.put("extra_nics", this.extraNics);
        }
        instance.put("ownership", this.ownership);
        instance.put("container_port", this.containerPort);
        instance.put("port_protocol", this.portProtocol);
        if (this.profile != null) {
            TemplateRef template = this.profile.template();
            if (template != null) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("id", template.id());
                ref.put("name", template.name());
                ref.put("version", template.version());
                instance.put("template", ref);
            }
            instance.put("crash_policy", this.profile.crashPolicy());
            instance.put("environment", this.profile.environmentName());
            instance.put("backup_target", this.profile.backupTargetName());
            if (this.profile.runtimeImage() != null) {
                instance.put("runtime_image", this.profile.runtimeImage());
            }
            if (this.profile.imageAppName() != null) {
                instance.put("image_app", this.profile.imageAppName());
            }
        }
        root.put("instance", instance);
        List<Map<String, Object>> volumeList = new ArrayList<>();
        for (VolumeEntry volume : this.volumes) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", volume.name());
            entry.put("path", volume.containerPath());
            entry.put("file", volume.file());
            entry.put("sha256", volume.sha256());
            entry.put("size", volume.size());
            volumeList.add(entry);
        }
        root.put("volumes", volumeList);
        List<Map<String, Object>> diskList = new ArrayList<>();
        for (DiskEntry disk : this.disks) {
            Map<String, Object> entry = new LinkedHashMap<>(payloadMap(disk.payload()));
            entry.put("device", disk.device());
            entry.put("size_gb", disk.sizeGb());
            diskList.add(entry);
        }
        root.put("disks", diskList);
        List<Map<String, Object>> hostVolumeList = new ArrayList<>();
        for (HostVolumeEntry volume : this.hostVolumes) {
            Map<String, Object> entry = new LinkedHashMap<>(payloadMap(volume.payload()));
            entry.putAll(declarationMap(volume.declaration()));
            hostVolumeList.add(entry);
        }
        root.put("host_volumes", hostVolumeList);
        if (!this.folders.isEmpty()) {
            List<Map<String, Object>> folderList = new ArrayList<>();
            for (FolderEntry folder : this.folders) {
                Map<String, Object> entry = new LinkedHashMap<>(payloadMap(folder.payload()));
                entry.put("name", folder.name());
                entry.put("quota_bytes", folder.quotaBytes());
                if (folder.usedBytes() != null) {
                    entry.put("used_bytes", folder.usedBytes());
                }
                entry.put("group", folder.group());
                List<Map<String, Object>> useList = new ArrayList<>();
                for (FolderUse use : folder.uses()) {
                    Map<String, Object> used = new LinkedHashMap<>();
                    used.put("computer", use.computer());
                    used.put("path", use.path());
                    used.put("writes", use.writes());
                    useList.add(used);
                }
                entry.put("uses", useList);
                folderList.add(entry);
            }
            root.put("folders", folderList);
        }
        if (this.application != null) {
            Map<String, Object> app = new LinkedHashMap<>();
            if (this.application.runtimeImage() != null) {
                app.put("runtime_image", this.application.runtimeImage());
            }
            if (this.application.artifact() != null) {
                app.put("artifact", payloadMap(this.application.artifact()));
            }
            if (this.application.commit() != null) {
                app.put("commit", this.application.commit());
            }
            if (this.application.recipe() != null) {
                app.put("recipe", this.application.recipe());
            }
            app.put("image", payloadMap(this.application.image()));
            List<Map<String, Object>> declarations = new ArrayList<>();
            for (VolumeDeclaration volume : this.application.declarations()) {
                declarations.add(declarationMap(volume));
            }
            app.put("declarations", declarations);
            root.put("application", app);
        }
        if (this.moved != null) {
            root.put("moved", this.moved);
        }
        if (!this.notKept.isEmpty()) {
            List<Map<String, Object>> notKeptList = new ArrayList<>();
            for (VolumeDeclaration volume : this.notKept) {
                notKeptList.add(declarationMap(volume));
            }
            root.put(NOT_KEPT_KEY, notKeptList);
        }
        if (!this.writeOnce.isEmpty()) {
            List<Map<String, Object>> listed = new ArrayList<>();
            for (WriteOnceEntry folder : this.writeOnce) {
                Map<String, Object> entry = new LinkedHashMap<>(declarationMap(folder.declaration()));
                entry.put("list_key", folder.listKey());
                entry.put("list_sha256", folder.listSha());
                entry.put("files", folder.files());
                entry.put("bytes", folder.bytes());
                listed.add(entry);
            }
            root.put(WRITE_ONCE_KEY, listed);
        }
        if (this.guest != null) {
            Map<String, Object> held = new LinkedHashMap<>();
            held.put("type", this.guest.type());
            held.put("pool", this.guest.pool());
            held.put("pool_driver", this.guest.poolDriver());
            held.put("root_disk_gb", this.guest.rootDiskGb());
            held.put("idmap", this.guest.idmap());
            List<Map<String, Object>> guestDiskList = new ArrayList<>();
            for (GuestDisk disk : this.guest.disks()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("device", disk.device());
                entry.put("size_gb", disk.sizeGb());
                guestDiskList.add(entry);
            }
            held.put("disks", guestDiskList);
            if (this.guest.rootBytes() != null) {
                held.put("root_bytes", this.guest.rootBytes());
            }
            if (this.guest.written() != null) {
                held.put(WRITTEN_KEY, new LinkedHashMap<>(this.guest.written()));
            }
            if (this.guest.lengths() != null) {
                held.put(LENGTHS_KEY, new LinkedHashMap<>(this.guest.lengths()));
            }
            if (this.guest.chunker() != null) {
                held.put("chunker", this.guest.chunker());
            }
            if (!this.guest.stateFiles().isEmpty()) {
                held.put("state_files", this.guest.stateFiles());
            }
            root.put(GUEST_KEY, held);
        }
        if (this.profile != null) {
            List<Map<String, Object>> variableList = new ArrayList<>();
            for (VariableEntry variable : this.profile.variables()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("key", variable.key());
                entry.put("kind", variable.kind());
                entry.put("value", variable.value());
                if (variable.delivery() != null) {
                    entry.put("delivery", variable.delivery());
                }
                variableList.add(entry);
            }
            root.put("variables", variableList);
            List<Map<String, Object>> fileList = new ArrayList<>();
            for (FileEntry file : this.profile.files()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", file.containerPath());
                entry.put("content", file.content());
                entry.put("mode", file.mode());
                entry.put("generated_by", file.generatedBy());
                fileList.add(entry);
            }
            root.put("files", fileList);
        }
        return root;
    }

    /**
     * The NON-sensitive summary stored on the backup row: no settings, no variable
     * values, no file contents -- COUNTS of them, which is what makes a row answer
     * "did this backup carry the instance's variables" without carrying them.
     */
    public @NonNull Map<String, Object> toSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("version", this.version);
        summary.put("created", this.created);
        summary.put("name", this.instanceName);
        summary.put("kind", this.kind);
        summary.put(PAYLOAD_KEY, this.payload);
        summary.put("image_reference", this.imageReference);
        summary.put("image_id", this.imageId);
        summary.put("install_media", this.installMedia);
        summary.put("volume_count", this.volumes.size());
        // AIDEV-NOTE: a backup whose folders are host volumes or owned folders carries no daemon volume: it says
        // nothing of volume bytes then (LE9: BK5 read "volume_bytes 0" while it held 3.7 GB of folders), and what its
        // folders hold under folder_bytes.
        if (!this.volumes.isEmpty()) {
            // A volume read by name into a Borg archive has no size before it is read: the sum stays unknown then.
            if (this.volumes.stream().allMatch(volume -> volume.size() >= 0)) {
                summary.put("volume_bytes", this.totalVolumeBytes());
            }
            summary.put(InstanceBackupModel.SUMMARY_VOLUMES,
                this.volumes.stream().map(VolumeEntry::containerPath).toList());
        }
        // A folder whose size its storage could not say leaves the sum unknown: never said as a smaller number.
        Long hostBytes = this.totalHostVolumeBytes();
        Long ownedBytes = this.totalFolderBytes();
        if ((!this.hostVolumes.isEmpty() || !this.folders.isEmpty()) && hostBytes != null && ownedBytes != null) {
            summary.put(InstanceBackupModel.SUMMARY_FOLDER_BYTES, Math.addExact(hostBytes, ownedBytes));
        }
        summary.put(InstanceBackupModel.SUMMARY_DISKS, this.guest != null
            ? this.guest.disks().stream().map(GuestDisk::device).toList()
            : this.disks.stream().map(DiskEntry::device).toList());
        if (this.guest != null) {
            summary.put(InstanceBackupModel.SUMMARY_GUEST, this.guest.type());
            if (GuestEntry.TYPE_MACHINE.equals(this.guest.type())) {
                summary.put(InstanceBackupModel.SUMMARY_GUEST_STATE, this.guest.stateFiles());
            }
        }
        summary.put(InstanceBackupModel.SUMMARY_HOST_VOLUMES,
            this.hostVolumes.stream().map(volume -> volume.declaration().name()).toList());
        if (!this.notKept.isEmpty()) {
            summary.put(InstanceBackupModel.SUMMARY_NOT_KEPT, this.notKept.stream().map(VolumeDeclaration::name)
                .toList());
        }
        if (!this.folders.isEmpty()) {
            summary.put(InstanceBackupModel.SUMMARY_FOLDERS, this.folders.stream().map(FolderEntry::name).toList());
        }
        if (this.profile != null) {
            TemplateRef template = this.profile.template();
            summary.put("template", template != null ? template.name() : null);
            summary.put("template_version", template != null ? template.version() : null);
            summary.put("variable_count", this.profile.variables().size());
            summary.put("file_count", this.profile.files().size());
        }
        if (this.application != null) {
            if (this.application.artifact() != null) {
                summary.put("artifact_sha256", this.application.artifact().sha256());
            }
            if (this.application.runtimeImage() != null) {
                summary.put("runtime_image", this.application.runtimeImage().get("name"));
            }
        }
        return summary;
    }

    /**
     * Parse a manifest map strictly: any missing required field is a refusal, because a
     * manifest a restore half-understands is worse than one it rejects. Versions below
     * {@link #FORMAT_VERSION} parse into the subset they can express (an older archive
     * must still restore); a version ABOVE it is refused whole, since a manifest written
     * by a newer build may mean something different by the fields this one recognises.
     */
    public static @NonNull BackupManifest fromMap(@Nullable Object parsed) throws IOException {
        if (!(parsed instanceof Map<?, ?> root)) {
            throw new IOException("Backup manifest is not a map");
        }
        if (!(root.get("version") instanceof Number version)
                || version.intValue() < VERSION_WITHOUT_PROFILE
                || version.intValue() > FORMAT_VERSION) {
            throw new IOException("Backup manifest version '" + root.get("version")
                + "' is not supported; this build reads versions "
                + VERSION_WITHOUT_PROFILE + " to " + FORMAT_VERSION);
        }
        String created = requireText(root.get("created"), "created");
        String controllerVersion = requireText(root.get("controller_version"), "controller_version");
        if (!(root.get("instance") instanceof Map<?, ?> instance)) {
            throw new IOException("Backup manifest has no 'instance' section");
        }
        String name = requireText(instance.get("name"), "instance.name");
        String kind = requireText(instance.get("kind"), "instance.kind");
        String payload = requireText(instance.get(PAYLOAD_KEY), "instance.payload");
        if (!PAYLOAD_VOLUME_TARS.equals(payload) && !PAYLOAD_INSTANCE_EXPORT.equals(payload)
                && !PAYLOAD_BORG_ARCHIVE.equals(payload) && !PAYLOAD_BORG_GUEST.equals(payload)
                && !PAYLOAD_BORG_VOLUMES.equals(payload)) {
            throw new IOException("Backup manifest payload kind '" + payload
                + "' is not one this build can unpack; the backup is refused whole");
        }
        if (!(instance.get("settings") instanceof Map<?, ?> settings)) {
            throw new IOException("Backup manifest has no 'instance.settings' map");
        }
        String imageReference = imageReferenceOf(instance.get("image_reference"), settings);
        String imageId = Texts.stringOrNull(instance.get("image_id"));
        List<String> installMedia = new ArrayList<>();
        if (instance.get("install_media") != null) {
            if (!(instance.get("install_media") instanceof List<?> media)) {
                throw new IOException("Backup manifest 'instance.install_media' is not a list");
            }
            for (Object medium : media) {
                installMedia.add(requireText(medium, "instance.install_media[]"));
            }
        }
        List<String> extraNics = null;
        if (instance.get("extra_nics") != null) {
            if (!(instance.get("extra_nics") instanceof List<?> nics)) {
                throw new IOException("Backup manifest 'instance.extra_nics' is not a list");
            }
            extraNics = new ArrayList<>();
            for (Object nic : nics) {
                extraNics.add(requireText(nic, "instance.extra_nics[]"));
            }
        }
        String ownership = instance.get("ownership") instanceof String packed ? packed : "";
        Integer containerPort = instance.get("container_port") instanceof Number port
            ? port.intValue() : null;
        String protocol = instance.get("port_protocol") instanceof String proto && !proto.isBlank()
            ? proto : "tcp";

        List<VolumeEntry> volumes = new ArrayList<>();
        boolean borgVolumes = PAYLOAD_BORG_VOLUMES.equals(payload);
        if (root.get("volumes") instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?> entry)) {
                    throw new IOException("Backup manifest volume entry is not a map");
                }
                String volumeName = requireText(entry.get("name"), "volumes[].name");
                String path = requireText(entry.get("path"), "volumes[].path");
                String file = requireText(entry.get("file"), "volumes[].file");
                String sha = borgVolumes ? Texts.stringOrNull(entry.get("sha256")) : requireText(entry.get("sha256"),
                    "volumes[].sha256");
                if (!(entry.get("size") instanceof Number size)) {
                    throw new IOException("Backup manifest volume '" + volumeName + "' has no size");
                }
                volumes.add(new VolumeEntry(volumeName, path, file, sha == null ? "" : sha, size.longValue()));
                requireSegment(volumeName, "volume name");
                requireSegment(file, "volume file");
                // AIDEV-NOTE: a Borg archive's volume is named by its POSITION (volumes/<n>), its size uncounted (-1)
                // and no checksum; never a name a manifest chose becomes a path.
                boolean shaped = borgVolumes ? (sha == null || sha.isEmpty()) && size.longValue() == -1
                    && String.valueOf(volumes.size()).equals(file)
                    : size.longValue() >= 0 && DigestAlgorithm.SHA_256.isHex(sha);
                if (!shaped || volumes.stream().filter(v -> v.name().equals(volumeName)
                            || v.file().equals(file)).count() > 1) {
                    throw new IOException("Invalid or duplicate backup volume inventory");
                }
            }
        }
        List<DiskEntry> disks = disksFrom(root.get("disks"), volumes);
        if (!disks.isEmpty() && !PAYLOAD_INSTANCE_EXPORT.equals(payload)) {
            throw new IOException("Backup manifest carries data disks for a '" + payload
                + "' payload; only an instance export names devices to point them at");
        }
        boolean folders = PAYLOAD_BORG_ARCHIVE.equals(payload) || PAYLOAD_BORG_GUEST.equals(payload) || borgVolumes;
        List<HostVolumeEntry> hostVolumes = hostVolumesFrom(root.get("host_volumes"), folders);

        InstanceProfile profile = version.intValue() > VERSION_WITHOUT_PROFILE
            ? profileFrom(root, instance) : null;

        ApplicationEntry application = applicationFrom(root, version.intValue());
        // An application's kept folders ride as host volumes since RB1 (held at one instant on its server), each one of
        // its own declarations and never beside a daemon-read payload of the same folder: none is restored twice.
        if (application != null) {
            Set<String> declared = new HashSet<>();
            application.declarations().forEach(volume -> declared.add(volume.name()));
            for (HostVolumeEntry volume : hostVolumes) {
                String folder = volume.declaration().name();
                if (!declared.contains(folder) || volumes.stream().anyMatch(read -> read.name().equals(folder))) {
                    throw new IOException("Backup manifest carries host volume '" + folder + "' that is no own"
                        + " declaration of the application, or carries it twice");
                }
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typedSettings = (Map<String, Object>) settings;
        BackupManifest manifest = new BackupManifest(version.intValue(), created, controllerVersion, name, kind,
            payload, typedSettings, imageReference, imageId, List.copyOf(installMedia),
            extraNics == null ? null : List.copyOf(extraNics), ownership, containerPort,
            protocol, List.copyOf(volumes), disks, hostVolumes, profile, application)
            .withFolders(foldersFrom(root.get("folders"), version.intValue(), folders));
        @SuppressWarnings("unchecked")
        Map<String, Object> moved = root.get("moved") instanceof Map<?, ?> carried
            ? (Map<String, Object>) carried : null;
        BackupManifest kept = manifest.withNotKept(notKeptFrom(root.get(NOT_KEPT_KEY)));
        kept = kept.withWriteOnce(writeOnceFrom(root.get(WRITE_ONCE_KEY)));
        GuestEntry guest = guestFrom(root.get(GUEST_KEY), PAYLOAD_BORG_GUEST.equals(payload));
        BackupManifest carrying = guest == null ? kept : kept.withGuest(guest);
        return moved == null ? carrying : carrying.withMoved(moved);
    }

    /** The key of the held guest; present exactly in a {@link #PAYLOAD_BORG_GUEST} manifest. */
    private static final String GUEST_KEY = "guest";

    /** The key of a machine's images' written bytes in its guest section (GuestEntry#written). */
    private static final String WRITTEN_KEY = "written_bytes";

    /** The key of a machine's images' lengths in its guest section (GuestEntry#lengths). */
    private static final String LENGTHS_KEY = "image_lengths";

    /** @return the held guest a manifest names, null in one of another payload; anything else refused */
    private static @Nullable GuestEntry guestFrom(@Nullable Object value, boolean whole) throws IOException {
        if (!whole) {
            if (value != null) {
                throw new IOException("Backup manifest names a held guest for a payload that holds none");
            }
            return null;
        }
        if (!(value instanceof Map<?, ?> entry)) {
            throw new IOException("Backup manifest of a held guest has no 'guest' section");
        }
        String type = requireText(entry.get("type"), "guest.type");
        if (!GuestEntry.TYPE_CONTAINER.equals(type) && !GuestEntry.TYPE_MACHINE.equals(type)) {
            throw new IOException("Backup manifest 'guest.type' '" + type + "' is no guest type this build knows");
        }
        String pool = requireText(entry.get("pool"), "guest.pool");
        String driver = requireText(entry.get("pool_driver"), "guest.pool_driver");
        Integer rootGb = sizeOf(entry.get("root_disk_gb"), "guest.root_disk_gb");
        Object idmap = entry.get("idmap");
        if (idmap != null && !(idmap instanceof String)) {
            throw new IOException("Backup manifest 'guest.idmap' is not a text");
        }
        List<GuestDisk> disks = new ArrayList<>();
        Set<String> devices = new HashSet<>();
        if (!(entry.get("disks") instanceof List<?> listed)) {
            throw new IOException("Backup manifest 'guest.disks' is not a list");
        }
        for (Object each : listed) {
            if (!(each instanceof Map<?, ?> disk)) {
                throw new IOException("Backup manifest guest disk is not a map");
            }
            String device = requireText(disk.get("device"), "guest.disks[].device");
            if (!devices.add(device)) {
                throw new IOException("Backup manifest names guest disk '" + device + "' twice");
            }
            disks.add(new GuestDisk(device, sizeOf(disk.get("size_gb"), "guest.disks[].size_gb")));
        }
        Object rootBytes = entry.get("root_bytes");
        if (rootBytes != null && (!(rootBytes instanceof Number number) || number.doubleValue() != number.longValue()
                || number.longValue() < 0)) {
            throw new IOException("Backup manifest 'guest.root_bytes' is not a size");
        }
        // Only the one chunker a machine's archive is made with, and none for a system container's.
        Object chunker = entry.get("chunker");
        if (chunker != null && !(GuestEntry.TYPE_MACHINE.equals(type)
                && BorgBackups.MACHINE_CHUNKER.equals(chunker))) {
            throw new IOException("Backup manifest 'guest.chunker' is not the chunker of its guest's type");
        }
        List<String> stateFiles = new ArrayList<>();
        Object files = entry.get("state_files");
        if (files != null && !(files instanceof List<?>)) {
            throw new IOException("Backup manifest 'guest.state_files' is not a list");
        }
        for (Object file : files == null ? List.of() : (List<?>) files) {
            String path = requireText(file, "guest.state_files[]");
            if (path.startsWith("/") || ("/" + path + "/").contains("/../") || ("/" + path + "/").contains("/./")) {
                throw new IOException("Backup manifest 'guest.state_files' names a path outside guest/");
            }
            stateFiles.add(path);
        }
        Long declaredRoot = rootBytes == null ? null : ((Number) rootBytes).longValue();
        List<String> images = new ArrayList<>(List.of(IncusDefinitions.ROOT_DEVICE));
        disks.forEach(disk -> images.add(disk.device()));
        Map<String, Long> written = imagesFrom(entry.get(WRITTEN_KEY), WRITTEN_KEY, type, images);
        Map<String, Long> lengths = imagesFrom(entry.get(LENGTHS_KEY), LENGTHS_KEY, type, images);
        if (lengths != null) {
            if (written == null) {
                throw new IOException("Backup manifest 'guest." + LENGTHS_KEY + "' names lengths without what its"
                    + " images write");
            }
            for (String image : images) {
                if (written.get(image) > lengths.get(image)) {
                    throw new IOException("Backup manifest 'guest." + WRITTEN_KEY + "' of " + image
                        + " is more than its image's length");
                }
            }
        }
        return new GuestEntry(type, pool, driver, rootGb, (String) idmap, List.copyOf(disks), declaredRoot,
            (String) chunker, List.copyOf(stateFiles), written, lengths);
    }

    /**
     * @return a machine's per-image figure under {@code key} as its guest section says it, null for none; refused
     *         unless it names exactly {@code images}, each a whole number of bytes from 0. A written figure above its
     *         image's length is refused by the caller, or at the open against the length Borg lists.
     */
    private static @Nullable Map<String, Long> imagesFrom(@Nullable Object value, @NonNull String key,
                                                         @NonNull String type, @NonNull List<String> images)
            throws IOException {
        if (value == null) {
            return null;
        }
        if (!GuestEntry.TYPE_MACHINE.equals(type) || !(value instanceof Map<?, ?> given)) {
            throw new IOException("Backup manifest 'guest." + key + "' is not a machine's map of its images");
        }
        if (!Set.copyOf(images).equals(given.keySet())) {
            throw new IOException("Backup manifest 'guest." + key + "' does not name exactly its images");
        }
        Map<String, Long> figures = new LinkedHashMap<>();
        for (String image : images) {
            Object bytes = given.get(image);
            if (!(bytes instanceof Number number) || number.doubleValue() != number.longValue()
                    || number.longValue() < 0) {
                throw new IOException("Backup manifest 'guest." + key + "' of " + image + " is not a size");
            }
            figures.put(image, number.longValue());
        }
        return Collections.unmodifiableMap(figures);
    }

    /** @return a size in GiB a manifest gives, null for none; a negative or fractional one refused */
    private static @Nullable Integer sizeOf(@Nullable Object value, @NonNull String field) throws IOException {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue() || number.intValue() < 0) {
            throw new IOException("Backup manifest '" + field + "' is not a size");
        }
        return number.intValue();
    }

    /** The key of the declarations of the folders that are not kept; absent when there are none. */
    private static final String NOT_KEPT_KEY = "not_kept_volumes";

    /** The key of the lists of the folders whose files never change; absent when there are none. */
    private static final String WRITE_ONCE_KEY = "write_once_volumes";

    private static @NonNull List<WriteOnceEntry> writeOnceFrom(@Nullable Object value) throws IOException {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IOException("Backup manifest '" + WRITE_ONCE_KEY + "' is not a list");
        }
        List<WriteOnceEntry> listed = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> entry) || !(entry.get("list_key") instanceof String key)
                    || !(entry.get("list_sha256") instanceof String sha) || !(entry.get("files") instanceof Number files)
                    || !(entry.get("bytes") instanceof Number bytes)) {
                throw new IOException("Backup manifest folder of files that never change does not name its list");
            }
            listed.add(new WriteOnceEntry(declarationFrom(entry, "folder of files that never change"), key, sha,
                files.intValue(), bytes.longValue()));
        }
        return listed;
    }

    /** The folders that are not kept, absent in a manifest of an app that has none (= none); each name once. */
    private static @NonNull List<VolumeDeclaration> notKeptFrom(@Nullable Object value) throws IOException {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IOException("Backup manifest '" + NOT_KEPT_KEY + "' is not a list");
        }
        List<VolumeDeclaration> declared = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> entry)) {
                throw new IOException("Backup manifest folder not kept is not a map");
            }
            VolumeDeclaration volume = declarationFrom(entry, "folder not kept");
            if (declared.stream().anyMatch(other -> other.name().equals(volume.name()))) {
                throw new IOException("Duplicate backup folder not kept: " + volume.name());
            }
            declared.add(volume);
        }
        return List.copyOf(declared);
    }

    /**
     * The owned folder inventory: absent (= none) in every manifest of an app that owns none, and refused in one
     * older than {@link #VERSION_FOLDERS}, which never wrote it. Each name and payload file appears once.
     */
    private static @NonNull List<FolderEntry> foldersFrom(@Nullable Object value, int version, boolean folders)
            throws IOException {
        if (value == null) {
            return List.of();
        }
        if (version < VERSION_FOLDERS || !(value instanceof List<?> list)) {
            throw new IOException("Backup manifest 'folders' is not a list of a version " + VERSION_FOLDERS
                + " manifest");
        }
        List<FolderEntry> owned = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> entry) || !(entry.get("uses") instanceof List<?> listedUses)) {
                throw new IOException("Backup manifest folder entry is not a map with its uses");
            }
            String name = requireText(entry.get("name"), "folder name");
            PayloadEntry payload = folders ? folderPayloadFrom(entry) : payloadFrom(entry);
            Long quota = entry.get("quota_bytes") instanceof Number number ? number.longValue() : null;
            if (quota != null && quota <= 0) {
                throw new IOException("Backup manifest folder '" + name + "' has a size limit that is not positive");
            }
            Long used = entry.get("used_bytes") instanceof Number number ? number.longValue() : null;
            if (used != null && used < 0) {
                throw new IOException("Backup manifest folder '" + name + "' holds a negative size");
            }
            Integer group = entry.get("group") instanceof Number number ? number.intValue() : null;
            List<FolderUse> uses = new ArrayList<>();
            for (Object listed : listedUses) {
                if (!(listed instanceof Map<?, ?> use) || !(use.get("writes") instanceof Boolean writes)) {
                    throw new IOException("Backup manifest folder use is incomplete");
                }
                uses.add(new FolderUse(requireText(use.get("computer"), "folder use computer"),
                    requireText(use.get("path"), "folder use path"), writes));
            }
            if (owned.stream().anyMatch(folder -> folder.name().equals(name)
                    || folder.payload().file().equals(payload.file()))) {
                throw new IOException("Invalid or duplicate backup folder inventory");
            }
            owned.add(new FolderEntry(name, quota, group, List.copyOf(uses), payload, used));
        }
        return List.copyOf(owned);
    }

    /** The host volume inventory, absent in a manifest written before host volumes were captured (= none). */
    private static @NonNull List<HostVolumeEntry> hostVolumesFrom(@Nullable Object value, boolean folders)
            throws IOException {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IOException("Backup manifest 'host_volumes' is not a list");
        }
        List<HostVolumeEntry> hostVolumes = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> entry)) {
                throw new IOException("Backup manifest host volume entry is not a map");
            }
            VolumeDeclaration declaration = declarationFrom(entry, "host volume");
            PayloadEntry payload = folders ? folderPayloadFrom(entry) : payloadFrom(entry);
            if (hostVolumes.stream().anyMatch(volume -> volume.declaration().name().equals(declaration.name())
                    || volume.payload().file().equals(payload.file()))) {
                throw new IOException("Invalid or duplicate backup host volume inventory");
            }
            hostVolumes.add(new HostVolumeEntry(declaration, payload));
        }
        return List.copyOf(hostVolumes);
    }

    private static @NonNull Map<String, Object> declarationMap(@NonNull VolumeDeclaration volume) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", volume.name());
        entry.put("path", volume.containerPath());
        entry.put("quota_bytes", volume.quotaBytes());
        entry.put("exclusive", volume.exclusive());
        entry.put("in_place", volume.inPlace());
        entry.put("managed", volume.managed());
        if (volume.area() != null) {
            entry.put("area", volume.area());
        }
        volume.inside().into(entry);
        return entry;
    }

    private static @NonNull VolumeDeclaration declarationFrom(@NonNull Map<?, ?> volume, @NonNull String what)
            throws IOException {
        if (!(volume.get("exclusive") instanceof Boolean exclusive)) {
            throw new IOException("Backup " + what + " declaration is incomplete");
        }
        String name = requireText(volume.get("name"), what + " name");
        requireSegment(name, what + " name");
        return new VolumeDeclaration(name, requireText(volume.get("path"), what + " path"),
            volume.get("quota_bytes") instanceof Number quota ? quota.longValue() : null, exclusive,
            Boolean.TRUE.equals(volume.get("in_place")), Boolean.TRUE.equals(volume.get("managed")),
            volume.get("area") instanceof String area && !area.isBlank() ? area : null,
            InsideFolders.from(volume));
    }

    /**
     * The disk inventory, absent in a manifest written before disks were captured (= none). Each device and payload
     * file appears once, and no disk file shadows a volume file.
     */
    private static @NonNull List<DiskEntry> disksFrom(@Nullable Object value, @NonNull List<VolumeEntry> volumes)
            throws IOException {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IOException("Backup manifest 'disks' is not a list");
        }
        List<DiskEntry> disks = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> entry) || !(entry.get("size_gb") instanceof Number sizeGb)) {
                throw new IOException("Backup manifest disk entry is not a map with a size_gb");
            }
            String device = requireText(entry.get("device"), "disks[].device");
            PayloadEntry payload = payloadFrom(entry);
            if (sizeGb.intValue() <= 0
                    || disks.stream().anyMatch(disk -> disk.device().equals(device)
                        || disk.payload().file().equals(payload.file()))
                    || volumes.stream().anyMatch(volume -> volume.file().equals(payload.file()))) {
                throw new IOException("Invalid or duplicate backup disk inventory");
            }
            disks.add(new DiskEntry(device, sizeGb.intValue(), payload));
        }
        return List.copyOf(disks);
    }

    /**
     * The image reference, required only where the captured settings' origin carries an image: an install-media VM
     * names none, and an older build wrote a blank one for it.
     */
    private static @Nullable String imageReferenceOf(@Nullable Object value, @NonNull Map<?, ?> settings)
            throws IOException {
        ImageOrigin origin;
        try {
            origin = ImageOrigin.fromKey(Texts.stringOrNull(settings.get(ImageOrigin.SETTING)));
        } catch (IllegalArgumentException unknown) {
            throw new IOException("Backup manifest settings declare an unknown image origin: "
                + unknown.getMessage(), unknown);
        }
        if (origin.carriesImage()) {
            return requireText(value, "instance.image_reference");
        }
        return Texts.stringOrNull(value);
    }

    private static Map<String, Object> payloadMap(PayloadEntry payload) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("file", payload.file());
        map.put("sha256", payload.sha256());
        if (payload.size() != null) {
            map.put("size", payload.size());
        }
        return map;
    }

    private static PayloadEntry payloadFrom(Object value) throws IOException {
        if (!(value instanceof Map<?, ?> map) || !(map.get("size") instanceof Number size)) {
            throw new IOException("Application backup payload inventory is missing");
        }
        String file = requireText(map.get("file"), "application payload file");
        requireSegment(file, "application payload file");
        String sha = requireText(map.get("sha256"), "application payload checksum");
        if (size.longValue() < 0 || !DigestAlgorithm.SHA_256.isHex(sha)) {
            throw new IOException("Invalid application backup payload inventory");
        }
        return new PayloadEntry(file, sha, size.longValue());
    }

    /** A Borg archive's folder payload: its folder's plain name, no checksum, the bytes it held when known. */
    private static PayloadEntry folderPayloadFrom(Object value) throws IOException {
        if (!(value instanceof Map<?, ?> map) || map.get("size") != null && (!(map.get("size") instanceof Number size)
                || size.longValue() < 0)) {
            throw new IOException("Backup folder payload inventory is missing");
        }
        String file = requireText(map.get("file"), "folder payload file");
        requireSegment(file, "folder payload file");
        return new PayloadEntry(file, "", map.get("size") instanceof Number size ? size.longValue() : null);
    }

    private static @Nullable ApplicationEntry applicationFrom(Map<?, ?> root, int version)
            throws IOException {
        if (!root.containsKey("application")) {
            return null;
        }
        if (version < 3 || !(root.get("application") instanceof Map<?, ?> app)
                || !(app.get("declarations") instanceof List<?> declared)) {
            throw new IOException("Application backup inventory is incomplete");
        }
        // An app built from its repository (a move's, carrying its commit) may run on no runtime image of the catalog.
        Map<?, ?> runtime = app.get("runtime_image") instanceof Map<?, ?> named ? named : null;
        if (runtime == null && app.get("commit") == null) {
            throw new IOException("Application backup inventory is incomplete");
        }
        if (runtime != null) {
            requireText(runtime.get("name"), "application.runtime_image.name");
        }
        List<VolumeDeclaration> declarations = new ArrayList<>();
        for (Object value : declared) {
            if (!(value instanceof Map<?, ?> volume)) {
                throw new IOException("Application backup volume declaration is incomplete");
            }
            VolumeDeclaration declaration = declarationFrom(volume, "application volume");
            if (declarations.stream().anyMatch(v -> v.name().equals(declaration.name()))) {
                throw new IOException("Duplicate application volume declaration");
            }
            declarations.add(declaration);
        }
        // A move's archive of an app built from its repository carries no artifact, the commit its image was made of.
        PayloadEntry artifact = app.get("artifact") == null ? null : payloadFrom(app.get("artifact"));
        PayloadEntry image = payloadFrom(app.get("image"));
        String commit = app.get("commit") == null ? null : requireText(app.get("commit"), "application.commit");
        if (artifact == null ? commit == null : artifact.file().equals(image.file())) {
            throw new IOException(artifact == null ? "Application backup carries neither its source nor its commit"
                : "Application image and source share a payload filename");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> runtimeImage = (Map<String, Object>) runtime;
        return new ApplicationEntry(runtimeImage, artifact, image, List.copyOf(declarations), commit,
            app.get("recipe") == null ? null : requireText(app.get("recipe"), "application.recipe"));
    }

    private static void requireSegment(String value, String field) throws IOException {
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9_.-]*") || value.equals("..")) {
            throw new IOException("Unsafe backup " + field);
        }
    }

    /** The profile half of a version-2-or-later manifest, parsed with the same strictness. */
    private static @NonNull InstanceProfile profileFrom(@NonNull Map<?, ?> root,
                                                        @NonNull Map<?, ?> instance)
            throws IOException {
        TemplateRef template = null;
        if (instance.get("template") instanceof Map<?, ?> ref) {
            if (!(ref.get("id") instanceof Number templateId)) {
                throw new IOException("Backup manifest template entry has no id");
            }
            String templateName = requireText(ref.get("name"), "instance.template.name");
            int templateVersion = ref.get("version") instanceof Number number
                ? number.intValue() : 1;
            template = new TemplateRef(templateId.intValue(), templateName, templateVersion);
        }
        String crashPolicy = instance.get("crash_policy") instanceof String policy
                && !policy.isBlank() ? policy : "none";
        String environment = Texts.stringOrNull(instance.get("environment"));
        String backupTarget = Texts.stringOrNull(instance.get("backup_target"));
        Map<String, Object> runtimeImage = null;
        if (instance.get("runtime_image") instanceof Map<?, ?> runtime) {
            requireText(runtime.get("name"), "instance.runtime_image.name");
            @SuppressWarnings("unchecked")
            Map<String, Object> identity = (Map<String, Object>) runtime;
            runtimeImage = identity;
        } else if (instance.get("runtime_image") != null) {
            throw new IOException("Backup manifest runtime_image is not a map");
        }

        List<VariableEntry> variables = new ArrayList<>();
        if (root.get("variables") instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?> entry)) {
                    throw new IOException("Backup manifest variable entry is not a map");
                }
                String key = requireText(entry.get("key"), "variables[].key");
                String kind = requireText(entry.get("kind"), "variables[].kind");
                String value = entry.get("value") instanceof String text ? text : "";
                String delivery = entry.get("delivery") instanceof String text ? text : null;
                variables.add(new VariableEntry(key, kind, value, delivery));
            }
        }

        List<FileEntry> files = new ArrayList<>();
        if (root.get("files") instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?> entry)) {
                    throw new IOException("Backup manifest file entry is not a map");
                }
                String path = requireText(entry.get("path"), "files[].path");
                String content = entry.get("content") instanceof String text ? text : "";
                String mode = entry.get("mode") instanceof String text && !text.isBlank()
                    ? text : "0644";
                files.add(new FileEntry(path, content, mode, Texts.stringOrNull(entry.get("generated_by"))));
            }
        }
        return new InstanceProfile(template, crashPolicy, environment, backupTarget,
            List.copyOf(variables), List.copyOf(files), runtimeImage, Texts.stringOrNull(instance.get("image_app")));
    }

    private static @NonNull String requireText(@Nullable Object value, @NonNull String field)
            throws IOException {
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        throw new IOException("Backup manifest is missing required field '" + field + "'");
    }
}
