package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusTransport;
import be.elevenways.hohenheim.server.instance.ProxmoxContainerConfig;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A machine brought in from a file on its server ({@code ImageOrigin.IMPORTED}): the file judged where it lies, then
 * streamed to the daemon as a transient image beside a metadata tarball Hohenheim writes, the workload made from it,
 * and the image deleted again.
 *
 * AIDEV-NOTE: measured on Daystrom (Incus 7.3, 2026-12-04): a split image whose rootfs part is a vzdump tar.zst is
 * accepted as it is (a container image) and a qcow2 sent as {@code rootfs.img} is a VM image; the daemon copies the
 * upload once into its image store and unpacks it at the first create, so the file is never unpacked twice and never
 * changed. A raw disk imports and then fails the create ("Image is not in qcow2 format"), so it is refused before,
 * its words giving the conversion: converting it here would stage a second whole copy beside the file (on Daystrom,
 * 2026-12-07, {@code qemu-img convert -f raw -O qcow2} of a fresh Debian 13 machine's 10 GiB raw disk took 1.3 s and
 * wrote 813 MB), while a Proxmox VM disk lies on a zvol or LVM volume its operator converts straight to qcow2 anyway.
 * A create that fails to unpack (a truncated archive) removes its own instance and volume but leaves the IMAGE, which
 * is why {@link #forget} runs after every create, failed or not.
 *
 * AIDEV-NOTE: the file is read through the server's own shell (its ssh lane, or locally on a local server), never by
 * the controller's file system, so a server reached over HTTPS imports a file that lies on that server.
 *
 * AIDEV-NOTE: the file may lie in a storage area of any server record of the same machine (ServerMachines: an Incus
 * host's Docker record and Incus record are two records of one machine), or in a shared folder of that machine named
 * by its code and a path inside it ({@code SF2/dump/vzdump-lxc-101.tar.zst}), which the caller may read. On the
 * Gobelijn move (2026-12-16) the archives lay in the pool's shared folder, an area of the machine's Docker record, and
 * its Incus record refused them, so 60 GB were copied by hand. A record whose shell does not run on its machine
 * (an Incus daemon over HTTPS alone) reads only its own areas and folders.
 */
public final class IncusMachineImport {

    /** How long the upload of one machine, and the create that unpacks it, may take. */
    public static final long DEADLINE_MS = Duration.ofHours(6).toMillis();

    /** The config key a workload carries, naming its transient image, until its daemon answered the create. */
    public static final String PENDING_KEY = "user.hohenheim.import";

    /** The file a vzdump container archive carries first. */
    static final String VZDUMP_CONFIG = "etc/vzdump/pct.conf";

    /** A file named by a shared folder's code and a path inside it: {@code SF2/dump/vzdump-lxc-101.tar.zst}. */
    private static final Pattern FOLDER_FILE = Pattern.compile("([A-Za-z]+[0-9]+)/(.*)");

    /** How much of a container archive is unpacked to find its first entry, PAX records included. */
    private static final int FIRST_ENTRY_BYTES = 64 * 1024;

    /** How much of a file's head is read to tell its format. */
    private static final int HEAD_BYTES = 512;

    /** The first bytes of an LZO file, the oldest vzdump compression, which no daemon reads. */
    private static final String LZO_MAGIC = "894c5a4f";

    /**
     * The room one archive entry may take on a pool beyond its bytes in the archive: one 4 KiB block, the most a
     * file's last block wastes on a filesystem of 4 KiB blocks.
     */
    static final long ENTRY_ALLOWANCE_BYTES = 4096;

    /** How many measured archives are remembered. */
    private static final int MEASURED_KEPT = 64;

    /** What the probe of qemu-img answers on a server that has none. */
    private static final String NO_QEMU_IMG = "noqemuimg";

    /** The incompatible feature bit of a qcow2 version 3 header that says its data lies in another file. */
    private static final long EXTERNAL_DATA_FILE_BIT = 1L << 2;

    /**
     * The archives measured already, by server, path and the file's identity (size, inode, modification and change
     * time), most recently used last.
     */
    private static final Map<String, Measured> MEASURED = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Measured> eldest) {
            return this.size() > MEASURED_KEPT;
        }
    };

    private final @NonNull Row server;
    private final @NonNull IncusClient incus;
    private final @NonNull IncusWorkloadType type;
    private final @NonNull HostShell shell;

    /**
     * A file judged importable.
     *
     * @param path     its real path on the server, links resolved
     * @param format   what it is
     * @param size     its size in bytes
     * @param config   the configuration a container archive carries first, null for a disk image
     * @param store    the images store it stages in, in words
     * @param data     the bytes its machine takes on the pool once made: a container archive's unpacked data and its
     *                 entries' allowance, a disk image's allocated blocks; null for a container archive judged without
     *                 reading it through ({@link #judge})
     * @param warnings what the import is admitted despite, in words: a disk it declares past its pool's free room, an
     *                 images store beside Hohenheim's own database
     */
    public record Source(@NonNull String path, @NonNull Format format, long size,
                         @Nullable ProxmoxContainerConfig config, @NonNull Microcopy store, @Nullable Long data,
                         @NonNull List<Microcopy> warnings) {
    }

    /** What a container archive holds: the bytes of its tar stream, headers included, and its entries. */
    private record Measured(long bytes, long entries) {

        /** @return the room its unpacked files take: its bytes and one block's allowance per entry */
        long room() {
            return Math.addExact(this.bytes, Math.multiplyExact(this.entries, ENTRY_ALLOWANCE_BYTES));
        }
    }

    /** The files Hohenheim imports, each the facts of how its kind reads it. */
    public enum Format {

        /** A vzdump container archive compressed with zstd, the Proxmox default. */
        ZSTD_TAR(ServerPrograms.ZSTD.command() + " -dc --"),

        /** A vzdump container archive compressed with gzip. */
        GZIP_TAR("gzip -dc --"),

        /** An uncompressed vzdump container archive. */
        PLAIN_TAR("cat --"),

        /** A qcow2 virtual machine disk. */
        QCOW2("cat --");

        private final @NonNull String reader;

        Format(@NonNull String reader) {
            this.reader = reader;
        }

        /** @return the workload flavour this format makes */
        public @NonNull IncusWorkloadType makes() {
            return switch (this) {
                case ZSTD_TAR, GZIP_TAR, PLAIN_TAR -> IncusWorkloadType.CONTAINER;
                case QCOW2 -> IncusWorkloadType.VIRTUAL_MACHINE;
            };
        }

        /** @return the multipart field the daemon reads the file from: a container's rootfs, a VM's disk */
        @NonNull String part() {
            return switch (this.makes()) {
                case CONTAINER -> "rootfs";
                case VIRTUAL_MACHINE -> "rootfs.img";
            };
        }
    }

    /**
     * Thrown when the daemon took the file but could not make the workload from it (a damaged or incomplete file);
     * nothing of the import is left behind by then.
     */
    public static final class UnpackFailed extends IOException {

        UnpackFailed(@NonNull IOException cause) {
            super("the daemon could not make the workload from the imported file: " + cause.getMessage(), cause);
        }
    }

    /** Thrown when the daemon ran out of room in its pool while it unpacked the file; nothing of it is left. */
    public static final class NoRoom extends IOException {

        NoRoom(@NonNull IOException cause) {
            super("the daemon ran out of room unpacking the imported file: " + cause.getMessage(), cause);
        }
    }

    /**
     * Thrown when the daemon's images store filled up while it took the file in, before any pool was touched.
     */
    public static final class StoreFull extends IOException {

        private final @NonNull Microcopy store;
        private final boolean noneLeft;

        StoreFull(@NonNull Microcopy store, @NonNull IOException cause, boolean noneLeft) {
            super("the daemon's image store filled up taking in the imported file: " + cause.getMessage(), cause);
            this.store = store;
            this.noneLeft = noneLeft;
        }

        /** @return the store that filled up, in words */
        public @NonNull Microcopy store() {
            return this.store;
        }

        /** @return whether the daemon was read afterwards and holds no image made for the workload */
        public boolean noneLeft() {
            return this.noneLeft;
        }
    }

    /**
     * The failure a create the daemon answered as failed is said as.
     *
     * AIDEV-NOTE: Incus 7.3 answers a create whose unpack filled its pool with "Unable to unpack image, run out of
     * disk space" (recorded on daystrom 2026-12-04, a 1.3 GB archive into a 300 MiB btrfs pool); every other failed
     * create is the file's own.
     */
    public static @NonNull IOException createFailure(@NonNull IOException refused) {
        String text = String.valueOf(refused.getMessage());
        return text.contains("run out of disk space") ? new NoRoom(refused) : new UnpackFailed(refused);
    }

    private IncusMachineImport(@NonNull Row server, @NonNull IncusClient incus, @NonNull IncusWorkloadType type) {
        this.server = server;
        this.incus = incus;
        this.type = type;
        this.shell = HostShell.forHost(server);
    }

    /**
     * @return the import lane of the named server's daemon
     * @throws IOException for a daemon no server record names, which has no storage area to import from
     */
    public static @NonNull IncusMachineImport on(@Nullable String serverName, @NonNull IncusClient incus,
                                                 @NonNull IncusWorkloadType type) throws IOException {
        Row server = serverName == null ? null : Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("An imported machine needs the server record its file lies on; this daemon has"
                + " none" + (serverName == null ? "" : " named '" + serverName + "'"));
        }
        return new IncusMachineImport(server, incus, type);
    }

    /**
     * Judges the file an imported machine names as a create may, reading only its head and its first entry: where it
     * lies, what it is, whether the daemon's images store has room to stage it, and, for a disk image whose data its
     * allocated blocks tell, whether its pool has room for what it becomes.
     *
     * AIDEV-NOTE: a container archive's data is NEVER measured here. The create judges inside its write transaction
     * (InstanceParts.place, in ResourceMutations.inMutationTransaction), and reading a 74 GB archive through there
     * held SQLite's one writer for minutes, so every other write failed busy after 5 s; its data and its pool's room
     * are judged by the deploy ({@link #judgeWhole}), which runs in no transaction, in the same words.
     *
     * @param rootDiskGb the root disk the workload declares, null for the image's own size
     * @param pool       the storage pool the workload declares, null for the server's default pool
     * @throws Violations in the operator's words, before anything exists on the server
     * @throws IOException when the server or its daemon cannot be asked, or answer in a shape no probe gives
     */
    public @NonNull Source judge(@NonNull String path, @Nullable Integer rootDiskGb,
                                @Nullable String pool) throws IOException {
        return judged(probe(path), rootDiskGb, pool, false);
    }

    /**
     * Judges the file as {@link #judge} does and, for a container archive, reads its data through once, judging its
     * pool's room for it: the deploy's judgement, made before anything is uploaded and outside every transaction.
     *
     * @throws Violations in the operator's words, before anything exists on the server
     * @throws IOException when the server or its daemon cannot be asked, or answer in a shape no probe gives
     */
    public @NonNull Source judgeWhole(@NonNull String path, @Nullable Integer rootDiskGb,
                                     @Nullable String pool) throws IOException {
        return judged(probe(path), rootDiskGb, pool, true);
    }

    /**
     * A file an imported machine names, as its server read it.
     *
     * @param real      its real path on the server, links resolved, in a storage area
     * @param key       the server, the real path and the file's identity (size, blocks, inode, modification and change
     *                  time), which a changed file changes
     * @param size      its size in bytes
     * @param allocated the bytes its blocks take
     * @param head      its first bytes in hex
     */
    public record Probed(@NonNull String real, @NonNull String key, long size, long allocated,
                         @NonNull String head) {
    }

    /**
     * Reads where the file an imported machine names really lies, its identity and its head, in one host command.
     *
     * AIDEV-NOTE: the storage area is judged on the path resolved without asking that it exists ({@code realpath -m}),
     * before its existence is said: a path outside every area is refused in the same words whether or not a file is
     * there, so an import answers nothing about the server's other files. A link is judged where it points.
     *
     * @throws Violations in the operator's words: outside every storage area, missing or unreadable
     * @throws IOException when the server answers in a shape the probe never gives
     */
    public @NonNull Probed probe(@NonNull String path) throws IOException {
        String serverName = String.valueOf((Object) this.server.get(HostModel.NAME));
        if (path.chars().anyMatch(Character::isISOControl)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_source_control_character")
                .withArg("server", serverName));
        }
        Place place = this.placeOf(path, serverName);
        String probe = "p=$(realpath -m -- " + HostShell.quote(place.hostPath()) + " 2>/dev/null) || exit 0\n"
            + "echo \"$p\"\n"
            + "if [ ! -e \"$p\" ]; then echo missing; exit 0; fi\n"
            + "if [ ! -f \"$p\" ] || [ ! -r \"$p\" ]; then echo unreadable; exit 0; fi\n"
            + "stat -c '%s %b %B %i %Y %Z' -- \"$p\"\n"
            + "head -c " + HEAD_BYTES + " -- \"$p\" | od -An -tx1 -v | tr -d ' \\n'; echo\n";
        HostShell.Result answer = this.shell.run(probe);
        List<String> lines = linesOf(answer);
        // A path the server cannot resolve lies in no area it can name.
        String real = lines.isEmpty() ? "" : lines.get(0);
        if (!lines.isEmpty() && !real.startsWith("/")) {
            throw unexpected(serverName, answer);
        }
        if (place.roots().stream().noneMatch(root -> real.startsWith(root + "/"))) {
            throw place.outside();
        }
        if (lines.size() < 2) {
            throw unexpected(serverName, answer);
        }
        if ("missing".equals(lines.get(1))) {
            throw refusal("import_source_missing", path, serverName);
        }
        if ("unreadable".equals(lines.get(1))) {
            throw refusal("import_source_unreadable", real, serverName);
        }
        long size;
        long allocated;
        String identity = lines.get(1);
        try {
            String[] stat = identity.split(" ");
            if (stat.length != 6) {
                throw unexpected(serverName, answer);
            }
            size = Long.parseLong(stat[0]);
            allocated = Math.multiplyExact(Long.parseLong(stat[1]), Long.parseLong(stat[2]));
        } catch (NumberFormatException | ArithmeticException notASize) {
            throw unexpected(serverName, answer);
        }
        // An empty file has no head line: it is then refused as a file of no known format.
        String head = lines.size() > 2 ? lines.get(2) : "";
        if (size < 0 || allocated < 0 || lines.size() > 3 || !head.matches("[0-9a-f]*")) {
            throw unexpected(serverName, answer);
        }
        return new Probed(real, serverName + "\n" + real + "\n" + identity, size, allocated, head);
    }

    /**
     * Judges the file an imported machine names, reading its head and, for a container archive whose data is
     * {@code measured}, its data once: where it lies, what it is, and whether the daemon's images store has room to
     * stage it and its pool room for what it becomes.
     *
     * AIDEV-NOTE: the room a machine needs in its pool is the data its file holds, never the disk it declares (until
     * 2026-12-07 the vzdump configuration's {@code size=} was judged, and archdev's 732 GB for 181 GB of data refused
     * imports that fit on lambik). A container archive is read once through the server's own decompressor into
     * {@code tar -t --totals}, nothing unpacked to disk: its tar stream's bytes (sparse files as stored, headers
     * included) plus {@link #ENTRY_ALLOWANCE_BYTES} per entry; measured on Daystrom 2026-12-07, a 1.19 GB zstd archive
     * of 1.47 GB and 40,789 entries read in 1.3 s, and its 389 MB tree of small files took 477 MB on ext4, under the
     * 587 MB judged. The result is remembered per file identity ({@link #MEASURED}), so a deploy tried again reads a
     * file once. A qcow2 disk's room is what it unpacks to ({@link #unpackedOf}), never less than its file's allocated
     * blocks: a COMPRESSED qcow2 takes more once made than its file does. The declared disk
     * (the configuration's root and backed-up mount points, a disk's virtual size or the declared root disk) is no
     * refusal: past the pool's free room it is said as a warning, as the guest can grow past the room. The file
     * itself stages in the images store first (IncusStores, measured), which counts against the pool only where the
     * store lies on the pool's own filesystem (a volume of that pool, or a folder on the filesystem a dir pool
     * shares); until 2026-12-06 its copy was judged against the pool alone, and a store on the root filesystem filled
     * it. The deploy holds the server's stores ({@link IncusStores#sharing}) from this judge to the create, so no
     * store moves in between.
     */
    private @NonNull Source judged(@NonNull Probed file, @Nullable Integer rootDiskGb, @Nullable String pool,
                                   boolean measured) throws IOException {
        String serverName = String.valueOf((Object) this.server.get(HostModel.NAME));
        String real = file.real();
        long size = file.size();
        String head = file.head();
        Format format = formatOf(head, real, serverName);
        // The pool and its room through the one gate every disk meets (IncusPools): a pool the server does not hold
        // is refused naming the ones it does.
        IncusPools.Placed placed = IncusPools.placeOn(serverName, this.incus, pool);
        long total = placed.space().totalBytes();
        // The images store the upload stages in, through the one gate of its room.
        IncusStores.Store store = IncusStores.of(this.server, this.incus, IncusStores.Kind.IMAGES, placed.name());
        IncusStores.requireRoom(serverName, store, size, real);
        List<Microcopy> warnings = new ArrayList<>();
        Microcopy slower = IncusStores.stagingWarning(serverName, store, Microcopy.literal(real));
        if (slower != null) {
            warnings.add(slower);
        }
        ProxmoxContainerConfig config = format.makes() == IncusWorkloadType.CONTAINER
            ? requireVzdump(format, real, serverName) : null;
        Long data;
        Long declared;
        if (config != null) {
            data = measured ? measure(format, real, serverName, file.key()).room() : null;
            declared = config.statedRoom();
        } else {
            long disk = HexFormat.fromHexDigitsToLong(head, 48, 64);
            // A size with its top bit set reads negative; none of zero or past the whole pool is a usable disk.
            if (disk <= 0 || disk > total) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_disk_unusable")
                    .withArg("path", real).withArg("server", serverName));
            }
            if (rootDiskGb != null && disk > rootDiskGb * (1L << 30)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_disk_larger_than_root")
                    .withArg("path", real).withArg("disk", disk).withArg("root", rootDiskGb));
            }
            requireStandalone(head, real, serverName);
            data = unpackedOf(real, serverName, file.allocated(), warnings);
            declared = rootDiskGb == null ? disk : Math.max(disk, rootDiskGb * (1L << 30));
        }
        if (data != null) {
            // A store on the pool's own filesystem holds the file there beside what it becomes, and keeps its reserve.
            long need = Math.addExact(store.withPool() ? Math.addExact(size, store.reserve()) : 0, data);
            Microcopy refusal = HohenheimMicrocopy.VIOLATIONS.of(declared == null ? "import_no_room_undeclared"
                    : "import_no_room").withArg("pool", placed.name()).withArg("server", serverName)
                .withArg("path", real).withArg("data", data);
            IncusPools.requireRoom(placed, need, declared == null ? refusal : refusal.withArg("declared", declared));
        }
        long free = placed.space().freeBytes();
        if (declared != null && declared > free) {
            Microcopy room = data == null ? HohenheimMicrocopy.INSTANCE.of("imported_room_warning_unmeasured")
                : HohenheimMicrocopy.INSTANCE.of("imported_room_warning").withArg("data", data);
            warnings.add(room.withArg("path", real).withArg("declared", declared).withArg("free", free)
                .withArg("pool", placed.name()).withArg("server", serverName));
        }
        if (declared == null && data != null) {
            Blast.log("INCUS IMPORT:", real, "states no size in its vzdump configuration; only the data it holds is"
                + " judged");
        }
        return new Source(real, format, size, config, store.words(), data, List.copyOf(warnings));
    }

    /**
     * The room a qcow2 disk takes once its machine is made: what {@code qemu-img measure} reads it unpacks to, never
     * less than its file's allocated blocks.
     *
     * AIDEV-NOTE: measured on Daystrom (Incus 7.3 over btrfs, qemu-img 11.0.3, 2026-12-07): the catalog's Debian 13
     * VM disk, a zlib-compressed qcow2 of 363 MB allocated, took 760 MiB as the made machine's volume, and
     * {@code qemu-img measure -O qcow2} read 804,519,936 bytes for it in a few milliseconds, reading only the disk's
     * tables; until 2026-12-07 its 363 MB were judged and a pool between the two failed at the create. A server
     * without qemu-img judges the allocated blocks alone, said as a warning naming the program: such a create that
     * runs out of room leaves nothing ({@link NoRoom}), so the warning never hides damage. Its answer is read as JSON;
     * a {@code required} that is no whole number above zero is no measure and refuses the disk as unreadable.
     *
     * @throws Violations {@code import_disk_unreadable} when qemu-img cannot read the disk
     */
    private long unpackedOf(@NonNull String real, @NonNull String serverName, long allocated,
                            @NonNull List<Microcopy> warnings) {
        String program = ServerPrograms.QEMU_IMG.command();
        String script = "command -v " + program + " >/dev/null || { echo " + NO_QEMU_IMG + "; exit 0; }\n"
            + "LC_ALL=C " + program + " measure --output=json -f qcow2 -O qcow2 " + HostShell.quote(real) + " 2>&1\n";
        HostShell.Result answer = this.shell.run(script);
        String text = answer.text().trim();
        if (NO_QEMU_IMG.equals(text)) {
            warnings.add(ServerPrograms.missingWords(ServerPrograms.QEMU_IMG, ServerPrograms.nameOf(serverName),
                HohenheimMicrocopy.HOST_PROGRAM.of("so_qemu_img_import").withArg("path", real)
                    .withArg("data", allocated)));
            return allocated;
        }
        Long required = answer.exitCode() == 0 ? requiredOf(text) : null;
        if (required == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_disk_unreadable").withArg("path", real)
                .withArg("server", serverName).withArg("said", text.length() > 300 ? text.substring(0, 300) + "..."
                    : text));
        }
        return Math.max(allocated, required);
    }

    /** @return the {@code required} bytes of qemu-img measure's JSON answer, null for none above zero or no JSON */
    static @Nullable Long requiredOf(@NonNull String json) {
        Object parsed;
        try {
            parsed = new Dry().parse(json);
        } catch (RuntimeException notJson) {
            return null;
        }
        Long required = parsed instanceof Map<?, ?> answer ? RawValues.parsedLong(answer.get("required")) : null;
        return required != null && required > 0 ? required : null;
    }

    /**
     * Refuses a qcow2 disk that reads another file of its server: one naming a backing file (header bytes 8 to 19,
     * its offset and length) or keeping its data in an external data file (incompatible feature bit 2 of a version 3
     * header, bytes 72 to 79). Read from the head alone, before qemu-img opens it.
     *
     * AIDEV-NOTE: qemu-img measure, and the daemon's unpack after it, OPEN what such a header names, as the server's
     * shell user and the daemon's root: a file naming a host file as its backing file would have that file read into
     * a guest's disk. The probe runs as {@link HostShell}'s user (root over a root ssh lane, else the controller's own
     * user) within {@link HostShell#TIMEOUT_SECONDS} seconds.
     *
     * @throws Violations {@code import_disk_backing} or {@code import_disk_data_file}
     */
    private static void requireStandalone(@NonNull String head, @NonNull String real, @NonNull String serverName) {
        long backingOffset = HexFormat.fromHexDigitsToLong(head, 16, 32);
        long backingSize = HexFormat.fromHexDigits(head, 32, 40);
        if (backingOffset != 0 || backingSize != 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_disk_backing").withArg("path", real)
                .withArg("server", serverName));
        }
        int version = HexFormat.fromHexDigits(head, 8, 16);
        if (version >= 3 && (HexFormat.fromHexDigitsToLong(head, 144, 160) & EXTERNAL_DATA_FILE_BIT) != 0) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_disk_data_file").withArg("path", real)
                .withArg("server", serverName));
        }
    }

    /**
     * Reads a container archive through the server's own decompressor into {@code tar -t --totals} once, nothing
     * unpacked, unless the same file was measured before.
     *
     * AIDEV-NOTE: GNU tar's "Total bytes read" counts whole records (10 KiB): an archive padded to its record, as
     * every GNU tar and so vzdump writes it, reads exactly (wc -c agreed on Daystrom), while one cut short of its
     * last record (Hohenheim's own Tar.Writer, a test's tiny archive reads 0) reads up to one record short, which
     * the entries' allowance covers many times over.
     *
     * @param key the server, the file's real path and its identity, which a changed file changes
     * @throws Violations {@code import_archive_unreadable} when the archive cannot be read to its end
     */
    private @NonNull Measured measure(@NonNull Format format, @NonNull String real, @NonNull String serverName,
                                      @NonNull String key) {
        synchronized (MEASURED) {
            Measured known = MEASURED.get(key);
            if (known != null) {
                return known;
            }
        }
        String script = "LC_ALL=C; export LC_ALL\n{ " + format.reader + " " + HostShell.quote(real)
            + " 2>/dev/null | tar -t --totals -f - | wc -l; } 2>&1\n";
        Instant started = Now.instant();
        HostShell.Result answer = this.shell.run(script, HostShell.PAYLOAD_TIMEOUT_SECONDS);
        Long bytes = null;
        Long entries = null;
        List<String> said = new ArrayList<>();
        for (String line : linesOf(answer)) {
            if (line.startsWith("Total bytes read: ")) {
                String count = line.substring("Total bytes read: ".length()).split(" ")[0];
                bytes = count.matches("[0-9]{1,18}") ? Long.parseLong(count) : null;
            } else if (line.matches("[0-9]{1,18}")) {
                entries = Long.parseLong(line);
            } else {
                said.add(line);
            }
        }
        if (bytes == null || entries == null) {
            String words = String.join(" ", said);
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_archive_unreadable").withArg("path", real)
                .withArg("server", serverName)
                .withArg("said", words.length() > 300 ? words.substring(0, 300) + "..." : words));
        }
        Measured measured = new Measured(bytes, entries);
        Blast.log("INCUS IMPORT:", real, "holds", bytes, "bytes in", entries, "entries, read in",
            Duration.between(started, Now.instant()).toMillis(), "ms");
        synchronized (MEASURED) {
            MEASURED.put(key, measured);
        }
        return measured;
    }

    /** @return the refusal of a probe answer in a shape the probe never gives */
    private static @NonNull IOException unexpected(@NonNull String serverName, HostShell.@NonNull Result answer) {
        String text = answer.text();
        return new IOException("server '" + serverName + "' answered the file probe in an unexpected shape (exit "
            + answer.exitCode() + "): " + (text.length() > 200 ? text.substring(0, 200) + "..." : text));
    }

    /**
     * Streams the judged file to the daemon as a transient image, telling {@code progress} how much of it went.
     *
     * AIDEV-NOTE: the image carries the workload's owner labels as its properties from the moment the daemon stores
     * it, so an image whose fingerprint never came back (an upload or a create that lost its answer) is still found
     * by what it is for ({@link #forgetLeftovers}).
     *
     * @param handle      the workload the image is made for, named in its {@link OwnerLabels#MADE_FOR} property
     * @param ownerLabels the owner labels of that workload, its other properties
     * @return the image's fingerprint, for {@link #forget} once the workload is made
     * @throws IOException when the file could not be read whole or the daemon refused it
     */
    public @NonNull String upload(@NonNull Source source, @NonNull String handle,
                                  @NonNull Map<String, String> ownerLabels, @NonNull ProgressSink progress)
            throws IOException {
        Map<String, String> properties = new LinkedHashMap<>(ownerLabels);
        properties.put(OwnerLabels.MADE_FOR, handle);
        byte[] metadata = metadataOf(source, properties);
        String boundary = "hohenheim-" + UUID.randomUUID();
        byte[] opening = (partHead(boundary, "metadata", "metadata.tar")).getBytes(StandardCharsets.US_ASCII);
        byte[] middle = ("\r\n" + partHead(boundary, source.format().part(), source.format().part()))
            .getBytes(StandardCharsets.US_ASCII);
        byte[] closing = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        IncusTransport.UploadBody body = new IncusTransport.UploadBody() {
            @Override
            public long length() {
                return opening.length + metadata.length + middle.length + source.size() + closing.length;
            }

            @Override
            public void writeTo(@NonNull OutputStream out) throws IOException {
                out.write(opening);
                out.write(metadata);
                out.write(middle);
                streamFile(source, out, progress);
                out.write(closing);
            }
        };
        try {
            return this.incus.importImage(body, "multipart/form-data; boundary=" + boundary, DEADLINE_MS);
        } catch (IOException refused) {
            if (!IncusStores.filledUp(refused)) {
                throw refused;
            }
            throw new StoreFull(source.store(), refused, noneLeft(handle));
        }
    }

    /** @return whether the daemon holds no image made for the workload, once any it does is deleted */
    private boolean noneLeft(@NonNull String handle) {
        try {
            forgetLeftovers(this.incus, handle);
            for (Map<String, Object> image : this.incus.images()) {
                if (handle.equals(RawValues.map(image.get("properties")).get(OwnerLabels.MADE_FOR))) {
                    return false;
                }
            }
            return true;
        } catch (IOException unread) {
            Blast.log("INCUS IMPORT: could not read the images left after a full store for", handle, "-",
                unread.getMessage());
            return false;
        }
    }

    /** Deletes the transient image; one already gone is no failure, any other is logged, never thrown over a create. */
    public static void forget(@NonNull IncusClient incus, @NonNull String fingerprint) {
        try {
            incus.deleteImage(fingerprint);
        } catch (IncusClient.ApiException absent) {
            if (!absent.isNotFound()) {
                Blast.log("INCUS IMPORT: could not delete the transient image", fingerprint, "-", absent.getMessage());
            }
        } catch (IOException unreachable) {
            Blast.log("INCUS IMPORT: could not delete the transient image", fingerprint, "-",
                unreachable.getMessage());
        }
    }

    /** Deletes every image an import made for the workload {@code handle}; one that cannot go is logged. */
    public static void forgetLeftovers(@NonNull IncusClient incus, @NonNull String handle) throws IOException {
        for (Map<String, Object> image : incus.images()) {
            if (handle.equals(RawValues.map(image.get("properties")).get(OwnerLabels.MADE_FOR))
                    && image.get("fingerprint") instanceof String fingerprint) {
                forget(incus, fingerprint);
            }
        }
    }

    /** @return the transient image an instance's unanswered import was made from, null for a made one */
    public static @Nullable String pendingImage(@NonNull Map<String, Object> instance) {
        return instance.get("config") instanceof Map<?, ?> config
            && config.get(PENDING_KEY) instanceof String fingerprint && !fingerprint.isBlank() ? fingerprint : null;
    }

    /**
     * Where a named file must lie: its path on the server, and the roots its real path may lie under, with the
     * refusal of a path under none of them.
     */
    private record Place(@NonNull String hostPath, @NonNull List<String> roots, @NonNull Violations outside) {
    }

    /**
     * @return where the file the setting names lies: in a shared folder of this machine by its code and a path inside
     *         it, else by its path in a storage area of a record of this machine
     * @throws Violations naming the folder when no folder of this machine the caller may read has that code
     */
    private @NonNull Place placeOf(@NonNull String asked, @NonNull String serverName) {
        Matcher named = FOLDER_FILE.matcher(asked);
        if (!asked.startsWith("/") && named.matches()) {
            Row folder = this.folderOnThisMachine(named.group(1), serverName);
            String root = SharedFolders.hostPathOf(folder);
            return new Place(root + "/" + named.group(2), List.of(root), Violations.ofForm(
                HohenheimMicrocopy.VIOLATIONS.of("import_source_outside_folder").withArg("path", asked)
                    .withArg("folder", named.group(1))));
        }
        List<String> roots = new ArrayList<>();
        List<Microcopy> areas = new ArrayList<>();
        for (Row record : this.machineRecords()) {
            for (StorageAreas.Area area : StorageAreas.of(record)) {
                roots.add(area.root());
                areas.add(area.words());
            }
        }
        return new Place(asked, roots, Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_source_outside_area")
            .withArg("path", asked).withArg("server", serverName).withArg("areas", areas)));
    }

    /**
     * @return the server's records whose files its shell reads: every record of its machine where its shell runs on
     *         that machine, else its own alone
     */
    private @NonNull List<Row> machineRecords() {
        return ServerMachines.reachesItself(this.server) ? ServerMachines.recordsOf(this.server) : List.of(this.server);
    }

    /**
     * @return the shared folder the code names, on a record of this machine whose files its shell reads and in the
     *         folder's own storage, the caller holding its read
     * @throws Violations {@code import_source_folder_unknown} for a code naming no such folder, the same for one on
     *                    another machine or mounted from one; {@code folder_files_not_permitted} for one the caller
     *                    may not read
     */
    private @NonNull Row folderOnThisMachine(@NonNull String code, @NonNull String serverName) {
        String key = RecordCodes.keyOfCode(SharedFolderModel.MODEL_ID, code);
        Integer id = key == null ? null : RawValues.parsedInt(key);
        Row folder = id == null ? null : Models.get(SharedFolderModel.class).findById(id);
        Object on = folder == null ? null : folder.get(SharedFolderModel.SERVER_ID);
        if (folder == null || RemoteFolders.isRemote(folder)
                || this.machineRecords().stream().noneMatch(record -> record.get(HostModel.ID).equals(on))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_source_folder_unknown")
                .withArg("folder", code).withArg("server", serverName));
        }
        FileRoot.folder(id).require(InstanceFiles.READ);
        return folder;
    }

    /** @return the format the file's head shows, when it is one this workload flavour imports */
    private @NonNull Format formatOf(@NonNull String head, @NonNull String real, @NonNull String serverName) {
        Format format = head.startsWith("28b52ffd") ? Format.ZSTD_TAR
            : head.startsWith("1f8b") ? Format.GZIP_TAR
            : head.startsWith("514649fb") && head.length() >= 64 ? Format.QCOW2
            : head.length() >= 2 * 262 && "7573746172".equals(head.substring(2 * 257, 2 * 262)) ? Format.PLAIN_TAR
            : null;
        if (format != null && format.makes() == this.type) {
            return format;
        }
        Microcopy refused = switch (this.type) {
            case CONTAINER -> HohenheimMicrocopy.VIOLATIONS.of(
                head.startsWith(LZO_MAGIC) ? "import_lzo" : "import_not_container_archive").withArg("path", real);
            case VIRTUAL_MACHINE -> HohenheimMicrocopy.VIOLATIONS.of("import_not_qcow2").withArg("path", real)
                .withArg("server", serverName);
        };
        throw Violations.ofForm(refused);
    }

    /**
     * Refuses an archive whose first entry is not a vzdump configuration: a tar of anything else is no machine.
     *
     * AIDEV-NOTE: the first entry is read through the server's own decompressor, cut at {@link #FIRST_ENTRY_BYTES},
     * and parsed by {@link Tar.Reader}, so PAX records GNU tar writes for {@code --xattrs} name it as tar itself does.
     *
     * AIDEV-NOTE: only the first entry is judged; every later one is unpacked by the daemon as it reads it. That is
     * the daemon's unpack of an operator's own file: only an installation operator may name one
     * (TenantWrites refuses image_origin imported to anyone else), so no tenant chooses what lands in a guest.
     *
     * @return the configuration it carries, read through the one key table ({@link ProxmoxContainerConfig})
     */
    private @NonNull ProxmoxContainerConfig requireVzdump(@NonNull Format format, @NonNull String real,
                                                          @NonNull String serverName) throws IOException {
        String script = (format == Format.ZSTD_TAR ? "command -v " + ServerPrograms.ZSTD.command()
            + " >/dev/null || { echo nozstd; exit 0; }\n" : "")
            + format.reader + " " + HostShell.quote(real) + " 2>/dev/null | head -c " + FIRST_ENTRY_BYTES
            + " | base64 -w0; echo\n";
        String text = this.shell.run(script).text().trim();
        if ("nozstd".equals(text)) {
            throw Violations.ofForm(ServerPrograms.missingWords(ServerPrograms.ZSTD, ServerPrograms.nameOf(serverName),
                HohenheimMicrocopy.HOST_PROGRAM.of("so_zstd_import")));
        }
        byte[] start;
        try {
            start = Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException notBase64) {
            start = new byte[0];
        }
        Tar.Entry first;
        byte[] config;
        try {
            Tar.Reader reader = new Tar.Reader(new ByteArrayInputStream(start));
            first = reader.next();
            config = first == null ? new byte[0] : reader.body().readAllBytes();
        } catch (IOException notTar) {
            first = null;
            config = new byte[0];
        }
        String name = first == null ? "" : first.name().startsWith("./") ? first.name().substring(2) : first.name();
        if (!VZDUMP_CONFIG.equals(name)) {
            throw Violations.ofForm(first == null
                ? HohenheimMicrocopy.VIOLATIONS.of("import_not_vzdump_unread").withArg("path", real)
                : HohenheimMicrocopy.VIOLATIONS.of("import_not_vzdump").withArg("path", real)
                    .withArg("found", first.name()));
        }
        return ProxmoxContainerConfig.parse(new String(config, StandardCharsets.UTF_8));
    }

    /** Copies exactly the file's judged size from the server into {@code out}, telling how far it is. */
    private void streamFile(@NonNull Source source, @NonNull OutputStream out, @NonNull ProgressSink progress)
            throws IOException {
        try (RunningProcess cat = this.shell.start("cat -- " + HostShell.quote(source.path()),
                Duration.ofMillis(DEADLINE_MS))) {
            if (cat == null) {
                throw new IOException("the server's shell could not start reading " + source.path());
            }
            InputStream in = cat.stdout();
            byte[] buffer = new byte[256 * 1024];
            long remaining = source.size();
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new IOException(source.path() + " ended before its " + source.size() + " bytes were read");
                }
                out.write(buffer, 0, read);
                remaining -= read;
                progress.reportProgress((double) (source.size() - remaining) / source.size());
            }
            ProcessOutcome outcome = cat.await();
            if (outcome.exitCode() != 0) {
                throw new IOException("reading " + source.path() + " ended with exit " + outcome.exitCode() + ": "
                    + cat.stderrSoFar().text().trim());
            }
        }
    }

    /**
     * @return the metadata tarball of the image: the daemon's architecture, the file it came from and the owner labels
     *         of the workload it is made for, as the image's properties
     */
    private byte @NonNull [] metadataOf(@NonNull Source source, @NonNull Map<String, String> ownerLabels)
            throws IOException {
        Object environment = this.incus.server().get("environment");
        List<?> architectures = environment instanceof Map<?, ?> map && map.get("architectures") instanceof List<?> l
            ? l : List.of();
        if (architectures.isEmpty()) {
            throw new IOException("the daemon named no architecture to import a machine for");
        }
        String name = source.path().substring(source.path().lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_");
        StringBuilder properties = new StringBuilder("  description: Imported by Hohenheim from " + name + "\n");
        ownerLabels.forEach((key, value) -> properties.append("  ").append(key).append(": \"")
            .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"\n"));
        byte[] yaml = ("architecture: " + architectures.get(0) + "\n"
            + "creation_date: " + Now.instant().getEpochSecond() + "\n"
            + "properties:\n" + properties).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        Tar.Writer writer = new Tar.Writer(tar, Tar.Ownerships.AS_ON_DISK);
        writer.addFile("metadata.yaml", yaml.length, 0644, Now.instant().getEpochSecond(),
            new ByteArrayInputStream(yaml));
        writer.finish();
        return tar.toByteArray();
    }

    private static @NonNull String partHead(@NonNull String boundary, @NonNull String name, @NonNull String file) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + file
            + "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
    }

    private static @NonNull List<String> linesOf(HostShell.@NonNull Result result) {
        List<String> lines = new ArrayList<>();
        for (String line : result.text().split("\n")) {
            if (!line.isBlank()) {
                lines.add(line.trim());
            }
        }
        return lines;
    }

    private static @NonNull Violations refusal(@NonNull String key, @NonNull String path, @NonNull String server) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(key).withArg("path", path).withArg("server", server));
    }
}
