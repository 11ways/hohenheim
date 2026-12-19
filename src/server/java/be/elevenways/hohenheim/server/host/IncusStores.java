package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.incus.IncusEndpoint;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseClaim;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where an Incus daemon keeps the images and backups it takes in (its stores), the room an imported machine's file
 * or an export needs there, the server setting that gives a store a custom volume of its own, and the one hold that
 * keeps a store from moving under the work that writes into it.
 *
 * AIDEV-NOTE: a daemon stages an upload in its images store before the file reaches any pool, so a pool with room
 * says nothing of it: on lambik (2026-12-06) a 59.9 GB vzdump filled the ROOT filesystem, which also holds the
 * control database. Measured on Incus 7.3 (daystrom 2026-12-06), a vzdump tar.zst of 304 MB and a qcow2 of 409 MB
 * each peaked at twice their size in the store during the upload ({@link #STAGE_FACTOR}), settled at once their size
 * as the image, and the create that unpacks them added nothing there (it writes into the pool).
 *
 * AIDEV-NOTE: room is judged per FILESYSTEM, named by the device findmnt gives a path (MAJ:MIN), never per pool name
 * or {@code stat}'s device: every btrfs subvolume has a device of its own (daystrom: 87 for a custom volume, 51 for
 * its pool's mount) while findmnt names the one filesystem (0:50 for both). A volume store's filesystem is its
 * pool's. A pool whose files live elsewhere than its folder (lvm) reads as the folder's filesystem, which only
 * counts more against it.
 *
 * AIDEV-NOTE: the volume names and the whole-gigabyte size rule are the installer's too
 * ({@code tools/install-host.sh --incus-images-volume}); ImportedMachineTest binds the two spellings.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusStores {

    /** How many times its own size an imported file takes in the images store at its peak (measured, see above). */
    public static final int STAGE_FACTOR = 2;

    /**
     * What stays free on a store's filesystem that also holds the control database: a full disk there stops
     * Hohenheim itself.
     */
    public static final long CONTROLLER_RESERVE_BYTES = ByteUnit.GIGABYTE.bytes(8);

    /** How long a daemon may take to move a store's files to or from its volume. */
    public static final long MOVE_DEADLINE_MS = Duration.ofHours(6).toMillis();

    /** What a volume may read in use and still count as empty: an empty btrfs subvolume reads 16 KiB. */
    static final long EMPTY_BYTES = ByteUnit.MEGABYTE.bytes(1);

    /**
     * How long a volume given back may take to read empty.
     *
     * AIDEV-NOTE: measured on Incus 7.3 over btrfs (daystrom 2026-12-07): right after the files moved back the
     * volume still read 1.25 GB, then 16 KiB 15 s later; the quota group counts at the next commit (30 s at most).
     */
    private static final Duration EMPTY_WAIT = Duration.ofSeconds(45);

    /** How often a volume given back is read while it does not read empty yet. */
    private static final Duration EMPTY_POLL = Duration.ofSeconds(3);

    /** The hold of one server's stores: shared by the work writing into them, exclusive for a move. */
    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("incus_store"), "hohenheim_incus_store_");

    /** {@code <pool>:<GB>}: a pool name, then whole gigabytes with no leading zero. */
    private static final Pattern ASKED = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9._-]*):([1-9][0-9]{0,6})$");

    /** The two stores of a daemon, each the facts of its daemon key and its volume. */
    public enum Kind {

        /** Images imported, copied or published: an imported machine's file stages here. */
        IMAGES("images", "import_store_controller"),

        /** Backups the daemon writes or receives: an exported or imported guest. */
        BACKUPS("backups", "export_store_controller");

        private final @NonNull String folder;
        private final @NonNull String controllerWords;

        Kind(@NonNull String folder, @NonNull String controllerWords) {
            this.folder = folder;
            this.controllerWords = controllerWords;
        }

        /** @return the daemon's configuration key naming the store's volume */
        public @NonNull String key() {
            return "storage." + this.folder + "_volume";
        }

        /** @return the custom volume Hohenheim and its installer make for the store */
        public @NonNull String volume() {
            return "hohenheim-" + this.folder;
        }

        /** @return server_set's argument giving the store a volume */
        public @NonNull String argument() {
            return "incus_" + this.folder + "_volume";
        }

        /** @return the store's folder in the daemon's own directory */
        public @NonNull String folder() {
            return this.folder;
        }

        /**
         * @return the folder a move that failed half-way leaves the store's files in (measured on Incus 7.3,
         *         daystrom 2026-12-07: the store a link into the volume, its files in this folder)
         */
        public @NonNull String temp() {
            return this.folder + ".temp";
        }

        /** @return what the store holds, in words */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.STORAGE_AREA.of("incus_store_" + this.folder);
        }

        /** @return server_set's entry for the store */
        public @NonNull FormEntry entry() {
            return Plain.of(StringField.builder(argument()).help(HohenheimMicrocopy.HELP.of(argument())).build());
        }
    }

    /**
     * One store as it is now.
     *
     * @param pool       the pool of its volume, null for the daemon's own directory
     * @param volume     its volume, null for the daemon's own directory
     * @param place      the folder it is in when no volume holds it
     * @param space      its size and free room
     * @param controller whether its filesystem holds the control database too
     * @param withPool   whether its filesystem is the one of the pool it was measured beside
     */
    public record Store(@NonNull Kind kind, @Nullable String pool, @Nullable String volume, @NonNull String place,
                        @NonNull DiskSpace space, boolean controller, boolean withPool) {

        /** @return the store in words: its volume, or the filesystem of its folder */
        public @NonNull Microcopy words() {
            if (this.volume != null) {
                return HohenheimMicrocopy.STORAGE_AREA.of(this.controller ? "incus_store_volume_controller"
                    : "incus_store_volume").withArg("volume", this.volume).withArg("pool", String.valueOf(this.pool));
            }
            return HohenheimMicrocopy.STORAGE_AREA.of(this.controller ? "incus_store_folder_controller"
                : "incus_store_folder").withArg("place", this.place);
        }

        /** @return what stays free beside what is written there: more where the control database would starve */
        public long reserve() {
            return reserveOf(this.controller);
        }
    }

    /** Work that may fail as a daemon or a shell does. */
    @FunctionalInterface
    public interface Work<T> {

        /** @return its outcome */
        T get() throws IOException;
    }

    /** The filesystem one path of a server lies on, as its shell measured it: its device, size and free room. */
    private record Measured(@NonNull String device, @NonNull DiskSpace space) {
    }

    /** How a store's folder stands now: a link into a volume (its target), a folder of its own, and a move's left. */
    private record Shape(@Nullable String link, boolean folder, boolean temp) {
    }

    /** A store's volume as server_set asks it. */
    record Asked(@NonNull String pool, int gigabytes) {
    }

    private IncusStores() {
    }

    /** @return the {@code pool/volume} the daemon names for the store, null when its own directory holds it */
    public static @Nullable String named(@NonNull IncusClient incus, @NonNull Kind kind) throws IOException {
        Map<String, Object> config = RawValues.map(incus.server().get("config"));
        String named = RawValues.trimmed(config.get(kind.key()));
        return named.isEmpty() ? null : named;
    }

    /**
     * Reads the store and its room now: a volume's from its daemon, a folder's from the server's shell, beside
     * whether its filesystem holds the control database and whether it is the filesystem of {@code pool}.
     *
     * @param pool the pool the work lands in, null when none is judged beside the store
     * @throws IOException when the daemon or the server's shell cannot be asked, or answer no room
     */
    public static @NonNull Store of(@NonNull Row server, @NonNull IncusClient incus, @NonNull Kind kind,
                                    @Nullable String pool) throws IOException {
        String named = named(incus, kind);
        String directory = IncusEndpoint.of(server).daemonDirectory();
        String folder = directory + "/" + kind.folder();
        String volumePool = null;
        String volume = null;
        if (named != null) {
            int slash = named.indexOf('/');
            if (slash <= 0 || slash == named.length() - 1) {
                throw new IOException("the daemon names '" + named + "' as its " + kind.key() + ", no pool/volume");
            }
            volumePool = named.substring(0, slash);
            volume = named.substring(slash + 1);
        }
        String measuredAt = volumePool == null ? folder : poolFolder(directory, volumePool);
        Set<String> paths = new LinkedHashSet<>(List.of(measuredAt));
        String poolAt = pool == null ? null : poolFolder(directory, pool);
        if (poolAt != null) {
            paths.add(poolAt);
        }
        String database = controlDatabaseOn(server);
        if (database != null) {
            paths.add(database);
        }
        Map<String, Measured> measured = measure(server, paths);
        Measured at = measured.get(measuredAt);
        boolean controller = database != null && at.device().equals(measured.get(database).device());
        boolean withPool = pool != null && (pool.equals(volumePool)
            || at.device().equals(measured.get(poolAt).device()));
        DiskSpace space = volumePool == null ? at.space() : volumeSpace(incus, kind, volumePool, volume);
        return new Store(kind, volumePool, volume, folder, space, controller, withPool);
    }

    /**
     * Refuses an imported file the images store has no room to stage: {@link #STAGE_FACTOR} times its size and the
     * store's {@link Store#reserve} must be free.
     *
     * @throws Violations {@code import_store_no_room}, naming the store, its room, the need and the way out
     */
    public static void requireRoom(@NonNull String serverName, @NonNull Store store, long fileBytes,
                                   @NonNull String path) {
        long need = Math.addExact(Math.multiplyExact(STAGE_FACTOR, fileBytes), store.reserve());
        if (store.space().freeBytes() < need) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("import_store_no_room")
                .withArg("server", serverName).withArg("store", store.words()).withArg("path", path)
                .withArg("free", store.space().freeBytes()).withArg("need", need)
                .withArg("reserve", store.reserve()).withArg("argument", Kind.IMAGES.argument()));
        }
    }

    /**
     * The warning work writing into a store on the control database's filesystem (an import staging, an export
     * written first) is admitted with, in words naming the store, what is written and the way out; null for a store
     * elsewhere.
     *
     * AIDEV-NOTE: a warning, never a refusal, as a server of one filesystem must still import and back up. Measured on
     * Daystrom (2026-12-07, ext4 root holding hohenheim.db and /var/lib/incus/images): while 3 GB writes streamed onto
     * that filesystem for 80 s, assistant reads took up to 19 s, every request thread parked in WriterGate.await
     * behind one writer stuck in its COMMIT (NativeDB.step), and the same writes onto another filesystem of the same
     * disk left them at most 4 s. Every assistant call writes (its session and its call record), so a read waits for
     * the single writer as a write does: the shape of the Kumulus rehearsal's 74 GB import on lambik (2026-12-07),
     * whose reads went unanswered for over 30 s while the health route, which writes nothing, answered at once. An
     * export writes the guest's whole data into the backups store the same way.
     *
     * @param what the file imported, or the app or volume exported, in words
     */
    public static @Nullable Microcopy stagingWarning(@NonNull String serverName, @NonNull Store store,
                                                     @NonNull Microcopy what) {
        if (!store.controller()) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE.of(store.kind().controllerWords).withArg("server", serverName)
            .withArg("store", store.words()).withArg("what", what).withArg("argument", store.kind().argument());
    }

    /**
     * Refuses an export the backups store has no room to write first: what it exports and the store's
     * {@link Store#reserve} must be free there. A daemon no server record names is not judged.
     *
     * @param bytes   what the export writes at most, as the daemon measures its subject
     * @param subject the app or volume exported, in words
     * @return the store judged, which {@link #stagingWarning} reads; null for a daemon no server record names
     * @throws Violations {@code export_store_no_room}, naming the store, its room, the need and the way out
     * @throws IOException when the daemon or the server's shell cannot be asked
     */
    public static @Nullable Store requireExportRoom(@Nullable String serverName, @NonNull IncusClient incus,
                                                    long bytes, @NonNull Microcopy subject) throws IOException {
        Row server = serverNamed(serverName);
        if (server == null) {
            return null;
        }
        Store store = of(server, incus, Kind.BACKUPS, null);
        long need = Math.addExact(bytes, store.reserve());
        if (store.space().freeBytes() < need) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("export_store_no_room")
                .withArg("server", String.valueOf(serverName)).withArg("store", store.words())
                .withArg("subject", subject).withArg("free", store.space().freeBytes()).withArg("need", need)
                .withArg("reserve", store.reserve()).withArg("argument", Kind.BACKUPS.argument()));
        }
        return store;
    }

    /**
     * Measures what an instance's root volume takes on its pool's filesystem, read on the daemon's machine: its folder's
     * allocated blocks, and for a virtual machine one 512th of its disk's whole size beside them for the blocks it
     * never wrote, which an export still carries compressed.
     *
     * AIDEV-NOTE: the daemon's {@code disk.root.usage} is no bound for an export. Measured on Daystrom (Incus 7.3,
     * btrfs, 2026-12-07): a Debian 13 VM read 212,746,240 bytes of usage (the volume's own exclusive extents, its image's
     * shared ones not counted) while its instance-only backup, written as Hohenheim asks, held 357,123,560 bytes and its
     * folder 1,005,920,256 allocated; a container made from an image read 16,384 against a 139,913,833-byte backup and
     * 413,036,544 allocated. A pool keeping no folder per instance (zfs, lvm) reads null, and its usage is used.
     *
     * @return the bytes, null where the pool keeps no folder of the instance or no server record names the daemon
     * @throws IOException when the server's shell cannot be asked or answers in another shape
     */
    public static @Nullable Long instanceVolumeBytes(@Nullable String serverName, @NonNull String pool,
                                                     @NonNull String handle, boolean machine) throws IOException {
        Row server = serverNamed(serverName);
        if (server == null) {
            return null;
        }
        requireShellOnDaemonMachine(server);
        HostShell shell = HostShell.forHost(server);
        String folder = poolFolder(IncusEndpoint.of(server).daemonDirectory(), pool) + "/"
            + (machine ? "virtual-machines" : "containers") + "/" + handle;
        String probe = "p=" + HostShell.quote(folder) + "\n"
            + "[ -d \"$p\" ] || { echo none; exit 0; }\n"
            + shell.sudo() + "du -sxB1 -- \"$p\" | cut -f1\n"
            + shell.sudo() + "du -sxB1 --apparent-size -- \"$p\" | cut -f1\n";
        HostShell.Result answer = shell.run(probe);
        String text = answer.text().trim();
        if (answer.ok() && text.equals("none")) {
            return null;
        }
        String[] lines = text.split("\n");
        Long allocated = lines.length == 2 ? RawValues.parsedLong(lines[0]) : null;
        Long apparent = lines.length == 2 ? RawValues.parsedLong(lines[1]) : null;
        if (!answer.ok() || allocated == null || apparent == null || allocated < 0 || apparent < 0) {
            throw new IOException("the server's shell did not measure " + folder + " (exit " + answer.exitCode()
                + "): " + text);
        }
        return machine ? Math.addExact(allocated, apparent / 512) : allocated;
    }

    /**
     * Runs work that writes into a server's stores (an import, a create from an image, an export) holding their
     * share, so no move of a store starts under it; a move running now is waited for. A daemon no server record
     * names holds nothing.
     *
     * @throws IOException what the work throws, or when a move held the stores for the whole wait
     */
    public static <T> T sharing(@Nullable String serverName, @NonNull Work<T> work) throws IOException {
        Row server = serverNamed(serverName);
        if (server == null) {
            return work.get();
        }
        Lease held = leases().acquireReentrant(LeaseClaim.shared(key(server)),
            InstanceOperationLock.Contention.QUEUE.waitSeconds());
        if (held == null) {
            throw new IOException("the stores of server '" + serverName + "' stayed in a move for the whole wait");
        }
        try (held) {
            return work.get();
        }
    }

    /**
     * Whether a daemon's refusal of an upload says its store filled up.
     *
     * AIDEV-NOTE: the daemon's words, recorded on Incus 7.3 (daystrom 2026-12-06, a volume with a quota): "write
     * /var/lib/incus/images/incus_build_N/incus_tar_N: disk quota exceeded" mid-upload, "mkdir .../incus_build_N:
     * disk quota exceeded" at its start; a full filesystem says "no space left on device" in the same place.
     */
    public static boolean filledUp(@NonNull IOException refused) {
        String said = String.valueOf(refused.getMessage());
        return said.contains("no space left on device") || said.contains("disk quota exceeded");
    }

    /**
     * server_set's argument for one store: judged now, before the call writes anything, and done after the call's
     * other settings were written, judged once more under the stores' hold.
     *
     * @param text {@code <pool>:<GB>}, or empty to give the store back to the daemon's own directory; null leaves it
     * @throws Violations naming the argument when the text is no such value, or the change would be refused now
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @NonNull Kind kind, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        String value = String.valueOf(text).trim();
        Asked asked = null;
        if (!value.isEmpty()) {
            Matcher matcher = ASKED.matcher(value);
            if (!matcher.matches() || !HostModel.isIncus(server)) {
                throw Violations.ofField(kind.argument(), text, HohenheimMicrocopy.VIOLATIONS.of("incus_store_invalid")
                    .withArg("argument", kind.argument()).withArg("value", value)
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
            asked = new Asked(matcher.group(1), Integer.parseInt(matcher.group(2)));
        }
        Asked chosen = asked;
        change(server, kind, chosen, false);
        return () -> change(server, kind, chosen, true);
    }

    /**
     * THE change of a store's volume, holding the server's stores exclusively: refused while any work holds their
     * share or the daemon runs a task, while the store stands as no finished move leaves it, or while what it holds
     * would not fit where it goes; else (when {@code act}) the volume made or resized and named, or the store given
     * back and its volume removed once it reads empty.
     *
     * AIDEV-NOTE: measured on Incus 7.3 (daystrom 2026-12-06/07): a move into a volume too small FAILS half-way and
     * leaves the store a link into the volume with its files in {@link Kind#temp}, the key unset; the same move asked
     * again is refused ("isn't empty"). So every change reads the folder's shape first and after a failure, and says
     * the repair instead of retrying. A running VM kept running through a move of the images store (its disk is in
     * its pool, never in a store).
     *
     * @param asked the volume asked, null to give the store back
     * @param act   false to judge only
     * @throws Violations naming the argument, in words
     */
    static void change(@NonNull Row server, @NonNull Kind kind, @Nullable Asked asked, boolean act) {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        Lease held = leases().acquire(LeaseClaim.exclusive(key(server)), 0);
        if (held == null) {
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_busy_share")
                .withArg("server", serverName).withArg("store", kind.words()));
        }
        try (held) {
            IncusClient incus;
            Work<Void> step;
            String before;
            try {
                incus = IncusClients.forHost(server);
                before = named(incus, kind);
                step = judged(server, incus, kind, asked, before);
            } catch (IOException unread) {
                Blast.log("INCUS STORES: could not read the", kind.folder(), "store of", serverName, "-",
                    unread.getMessage());
                throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_unread")
                    .withArg("server", serverName).withArg("store", kind.words()));
            }
            if (!act) {
                return;
            }
            try {
                step.get();
            } catch (IOException failed) {
                throw refused(kind, asked, afterFailure(server, incus, kind, before, failed));
            }
        }
    }

    /** @return the change {@link #change} does, its gates passed; each gate refuses in words */
    private static @NonNull Work<Void> judged(@NonNull Row server, @NonNull IncusClient incus, @NonNull Kind kind,
                                              @Nullable Asked asked, @Nullable String before) throws IOException {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        List<String> tasks = incus.runningTasks();
        if (!tasks.isEmpty()) {
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_busy_tasks")
                .withArg("server", serverName).withArg("tasks", String.join(", ", tasks))
                .withArg("store", kind.words()));
        }
        Microcopy irregular = irregular(server, kind, before, shapeOf(server, kind));
        if (irregular != null) {
            throw refused(kind, asked, irregular);
        }
        String beforePool = before == null ? null : before.substring(0, before.indexOf('/'));
        String beforeVolume = before == null ? null : before.substring(before.indexOf('/') + 1);
        if (kind == Kind.BACKUPS && (asked != null || before != null)) {
            // What a backups store holds is root's to read; the daemon lists every backup it keeps there.
            List<String> backups = incus.storedBackups();
            if (!backups.isEmpty()) {
                throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_backups_held")
                    .withArg("server", serverName).withArg("count", backups.size())
                    .withArg("names", String.join(", ", backups)));
            }
        }
        if (asked == null) {
            if (before == null) {
                // Given back already: a volume of Hohenheim's own name an earlier give-back kept goes once empty.
                List<String> left = new ArrayList<>();
                for (String pool : IncusPools.names(incus)) {
                    Map<String, Object> volume = incus.customVolume(pool, kind.volume());
                    if (volume != null && unused(volume)) {
                        left.add(pool);
                    }
                }
                return () -> {
                    for (String pool : left) {
                        removeOnceEmpty(incus, kind, pool, serverName);
                    }
                    return null;
                };
            }
            // The files return to the daemon's own directory: they and its reserve must fit there.
            long holds = heldIn(incus, kind, beforePool, beforeVolume);
            String directory = IncusEndpoint.of(server).daemonDirectory();
            String database = controlDatabaseOn(server);
            Set<String> paths = new LinkedHashSet<>(List.of(directory));
            if (database != null) {
                paths.add(database);
            }
            Map<String, Measured> measured = measure(server, paths);
            Measured home = measured.get(directory);
            long reserve = reserveOf(database != null && home.device().equals(measured.get(database).device()));
            if (home.space().freeBytes() < Math.addExact(holds, reserve)) {
                throw refused(kind, null, HohenheimMicrocopy.VIOLATIONS.of("incus_store_home_no_room")
                    .withArg("server", serverName).withArg("store", kind.words()).withArg("place", directory)
                    .withArg("free", home.space().freeBytes()).withArg("held", holds).withArg("reserve", reserve)
                    .withArg("volume", before));
            }
            return () -> {
                unset(incus, kind);
                // Only a volume of Hohenheim's own name goes, once nothing uses it: one made by hand stays as it is.
                Map<String, Object> volume = kind.volume().equals(beforeVolume)
                    ? incus.customVolume(beforePool, beforeVolume) : null;
                if (volume != null && unused(volume)) {
                    removeOnceEmpty(incus, kind, beforePool, serverName);
                }
                return null;
            };
        }
        if (!IncusPools.names(incus).contains(asked.pool())) {
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("storage_pool_unknown")
                .withArg("server", serverName).withArg("pool", asked.pool())
                .withArg("pools", String.join(", ", IncusPools.names(incus))));
        }
        long size = ByteUnit.GIGABYTE.bytes(asked.gigabytes());
        String target = asked.pool() + "/" + kind.volume();
        Map<String, Object> existing = incus.customVolume(asked.pool(), kind.volume());
        long inVolume = existing == null ? 0 : usedOf(incus, asked.pool(), kind.volume());
        if (existing != null && !target.equals(before) && inVolume > EMPTY_BYTES) {
            // Incus moves a store only into an empty volume (measured: "isn't empty").
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_volume_not_empty")
                .withArg("server", serverName).withArg("pool", asked.pool()).withArg("volume", kind.volume())
                .withArg("used", inVolume));
        }
        // What the volume holds once the store is in it, whether it moves there now or is resized there.
        long holds = before == null ? listed(incus, kind) : heldIn(incus, kind, beforePool, beforeVolume);
        long least = Math.addExact(holds, DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
        if (size < least) {
            long whole = ByteUnit.GIGABYTE.factor();
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_too_small")
                .withArg("server", serverName).withArg("store", kind.words()).withArg("held", holds)
                .withArg("asked", size).withArg("least", Math.ceilDiv(least, whole) * whole));
        }
        // The pool must have room for all the volume may grow to, past what it holds there already.
        IncusPools.Placed placed = IncusPools.placeOn(serverName, incus, asked.pool());
        long grows = size - (target.equals(before) ? holds : inVolume);
        if (placed.space().freeBytes() < grows) {
            throw refused(kind, asked, HohenheimMicrocopy.VIOLATIONS.of("incus_store_pool_no_room")
                .withArg("server", serverName).withArg("pool", asked.pool())
                .withArg("free", placed.space().freeBytes()).withArg("need", grows));
        }
        return () -> {
            String sized = asked.gigabytes() + "GiB";
            if (existing == null) {
                Map<String, Object> definition = new LinkedHashMap<>();
                definition.put("name", kind.volume());
                definition.put("type", "custom");
                definition.put("content_type", "filesystem");
                definition.put("config", Map.of("size", sized));
                incus.createCustomVolume(asked.pool(), definition);
            } else {
                Map<String, Object> config = new LinkedHashMap<>(RawValues.map(existing.get("config")));
                if (!sized.equals(config.get("size"))) {
                    config.put("size", sized);
                    incus.updateCustomVolume(asked.pool(), kind.volume(), Map.of("config", config,
                        "description", RawValues.trimmed(existing.get("description"))));
                }
            }
            if (!target.equals(before)) {
                incus.updateServerConfig(Map.of(kind.key(), target), MOVE_DEADLINE_MS);
            }
            return null;
        };
    }

    /**
     * The words of a change the daemon refused: its detail logged, then where the store stands now, read back.
     *
     * @param before the volume the daemon named before the change, null for its own directory
     */
    private static @NonNull Microcopy afterFailure(@NonNull Row server, @NonNull IncusClient incus,
                                                   @NonNull Kind kind, @Nullable String before,
                                                   @NonNull IOException failed) {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        Blast.log("INCUS STORES: server", serverName, "refused the change of its", kind.folder(), "store -",
            failed.getMessage());
        try {
            String now = named(incus, kind);
            Microcopy irregular = irregular(server, kind, now, shapeOf(server, kind));
            if (irregular != null) {
                return irregular;
            }
            return HohenheimMicrocopy.VIOLATIONS.of(Objects.equals(now, before) ? "incus_store_failed"
                : "incus_store_failed_moved").withArg("server", serverName).withArg("store", kind.words())
                .withArg("where", now == null ? HohenheimMicrocopy.STORAGE_AREA.of("incus_store_named_none")
                    : HohenheimMicrocopy.STORAGE_AREA.of("incus_store_named_volume").withArg("volume", now));
        } catch (IOException | RuntimeException unread) {
            Blast.log("INCUS STORES: could not read back the", kind.folder(), "store of", serverName, "-",
                unread.getMessage());
            return HohenheimMicrocopy.VIOLATIONS.of("incus_store_failed_unchecked").withArg("server", serverName)
                .withArg("store", kind.words());
        }
    }

    /**
     * @param named the volume the daemon names for the store now, null for none
     * @return the words of a store whose folder stands as no finished move leaves it, null when it stands as one does
     */
    private static @Nullable Microcopy irregular(@NonNull Row server, @NonNull Kind kind, @Nullable String named,
                                                 @NonNull Shape shape) {
        if (!shape.temp() && (named == null ? shape.link() == null : !shape.folder())) {
            return null;
        }
        String directory = IncusEndpoint.of(server).daemonDirectory();
        String folder = directory + "/" + kind.folder();
        String temp = directory + "/" + kind.temp();
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        if (named == null && shape.link() != null && shape.temp()) {
            return HohenheimMicrocopy.VIOLATIONS.of("incus_store_half_moved").withArg("server", serverName)
                .withArg("store", kind.words()).withArg("folder", folder).withArg("link", shape.link())
                .withArg("temp", temp);
        }
        Microcopy state = shape.temp()
            ? HohenheimMicrocopy.STORAGE_AREA.of("incus_store_state_temp").withArg("temp", temp)
            : shape.link() != null
                ? HohenheimMicrocopy.STORAGE_AREA.of("incus_store_state_link").withArg("folder", folder)
                    .withArg("link", shape.link())
                : HohenheimMicrocopy.STORAGE_AREA.of("incus_store_state_folder").withArg("folder", folder);
        return HohenheimMicrocopy.VIOLATIONS.of("incus_store_irregular").withArg("server", serverName)
            .withArg("store", kind.words()).withArg("state", state)
            .withArg("named", named == null ? HohenheimMicrocopy.STORAGE_AREA.of("incus_store_named_none")
                : HohenheimMicrocopy.STORAGE_AREA.of("incus_store_named_volume").withArg("volume", named));
    }

    /** @return how the store's folder stands now, as the server's shell reads it */
    private static @NonNull Shape shapeOf(@NonNull Row server, @NonNull Kind kind) throws IOException {
        requireShellOnDaemonMachine(server);
        String directory = IncusEndpoint.of(server).daemonDirectory();
        String probe = "p=" + HostShell.quote(directory + "/" + kind.folder()) + "\n"
            + "if [ -L \"$p\" ]; then echo \"link $(readlink -- \"$p\")\"; elif [ -d \"$p\" ]; then echo folder;"
            + " else echo none; fi\n"
            + "if [ -e " + HostShell.quote(directory + "/" + kind.temp()) + " ]; then echo temp; else echo kept; fi\n";
        HostShell.Result answer = HostShell.forHost(server).run(probe);
        String[] lines = answer.text().trim().split("\n");
        if (!answer.ok() || lines.length != 2 || !(lines[1].equals("temp") || lines[1].equals("kept"))) {
            throw new IOException("the server's shell did not read the " + kind.folder() + " folder (exit "
                + answer.exitCode() + "): " + answer.text().trim());
        }
        String first = lines[0].trim();
        return new Shape(first.startsWith("link ") ? first.substring("link ".length()) : null,
            first.equals("folder"), lines[1].equals("temp"));
    }

    /**
     * Measures the filesystem each path lies on (the nearest existing folder for one that does not exist yet).
     *
     * @throws IOException when no shell reaches the daemon's machine, or it answers in another shape
     */
    private static @NonNull Map<String, Measured> measure(@NonNull Row server, @NonNull Set<String> paths)
            throws IOException {
        requireShellOnDaemonMachine(server);
        StringBuilder probe = new StringBuilder();
        for (String path : paths) {
            probe.append("p=").append(HostShell.quote(path))
                .append("; while [ ! -e \"$p\" ]; do p=$(dirname -- \"$p\"); done\n")
                .append("echo \"device $(findmnt -n -o MAJ:MIN -T \"$p\" | head -n 1)\"\n")
                .append("df -P -B1 -- \"$p\" | tail -n 1\n");
        }
        HostShell.Result answer = HostShell.forHost(server).run(probe.toString());
        String[] lines = answer.text().trim().split("\n");
        if (!answer.ok() || lines.length != 2 * paths.size()) {
            throw new IOException("the server's shell did not measure " + paths + " (exit " + answer.exitCode()
                + "): " + answer.text().trim());
        }
        Map<String, Measured> measured = new LinkedHashMap<>();
        int at = 0;
        for (String path : paths) {
            // findmnt pads its column ("device   0:51 "), so the words are split, never matched as typed.
            String[] device = lines[at].trim().split("\\s+");
            String[] columns = lines[at + 1].trim().split("\\s+", 6);
            at += 2;
            if (device.length != 2 || !device[0].equals("device") || !device[1].matches("[0-9]+:[0-9]+")
                    || columns.length != 6) {
                throw new IOException("the server's shell measured " + path + " in an unexpected shape: "
                    + answer.text().trim());
            }
            try {
                long total = Long.parseLong(columns[1]);
                long free = Long.parseLong(columns[3]);
                measured.put(path, new Measured(device[1], new DiskSpace(total, Math.min(total, free))));
            } catch (NumberFormatException unreadable) {
                throw new IOException("the server's shell measured " + path + " in an unexpected shape: "
                    + answer.text().trim());
            }
        }
        return measured;
    }

    /**
     * @throws IOException for a daemon reached over https with no ssh lane: the server's shell is then the
     *                     controller's own, on another machine than the daemon's folders
     */
    private static void requireShellOnDaemonMachine(@NonNull Row server) throws IOException {
        if (IncusEndpoint.of(server).https() && HostShell.machineOf(server) == null) {
            throw new IOException("no shell of server '" + server.get(HostModel.NAME)
                + "' reaches the machine of its daemon");
        }
    }

    /**
     * Gives a store back to the daemon's own directory.
     *
     * AIDEV-NOTE: measured on Incus 7.3 (daystrom 2026-12-06 twice, 2026-12-07 once of twice): the first unset of a
     * store that was used may move its files back and then fail unmounting the volume ("Failed to umount storage
     * volume ...: In use"), the key still set; the same unset asked once more finds the files home and ends it. So a
     * busy refusal is asked once again, never more.
     */
    private static void unset(@NonNull IncusClient incus, @NonNull Kind kind) throws IOException {
        try {
            incus.updateServerConfig(Map.of(kind.key(), ""), MOVE_DEADLINE_MS);
        } catch (IncusClient.ApiException busy) {
            if (!busy.isBusy()) {
                throw busy;
            }
            incus.updateServerConfig(Map.of(kind.key(), ""), MOVE_DEADLINE_MS);
        }
    }

    /**
     * Removes the store's own volume of a pool once it reads empty (its quota counted, see {@link #EMPTY_WAIT}).
     *
     * @throws Violations {@code incus_store_volume_kept} when it still reads more than empty, kept
     */
    private static void removeOnceEmpty(@NonNull IncusClient incus, @NonNull Kind kind, @NonNull String pool,
                                        @NonNull String serverName) throws IOException {
        Now.Deadline deadline = Now.deadline(EMPTY_WAIT);
        long used = usedOf(incus, pool, kind.volume());
        while (used > EMPTY_BYTES && !deadline.passed()) {
            try {
                Pace.sleep(EMPTY_POLL);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                break;
            }
            used = usedOf(incus, pool, kind.volume());
        }
        if (used > EMPTY_BYTES) {
            throw refused(kind, null, HohenheimMicrocopy.VIOLATIONS.of("incus_store_volume_kept")
                .withArg("server", serverName).withArg("store", kind.words()).withArg("pool", pool)
                .withArg("volume", kind.volume()).withArg("used", used));
        }
        incus.deleteCustomVolume(pool, kind.volume());
    }

    /** @return whether no instance or profile uses a volume */
    private static boolean unused(@NonNull Map<String, Object> volume) {
        return !(volume.get("used_by") instanceof List<?> users) || users.isEmpty();
    }

    /** @return what a volume reads in use now, 0 when the daemon reports nothing */
    private static long usedOf(@NonNull IncusClient incus, @NonNull String pool, @NonNull String volume)
            throws IOException {
        Long used = incus.customVolumeUsedBytes(pool, volume);
        return used == null ? 0 : used;
    }

    /**
     * @return what the daemon lists of the store: its images' sizes; a backups store's backups refuse a move
     *         ({@code incus_store_backups_held}) and a running backup is a task, so it lists nothing
     */
    private static long listed(@NonNull IncusClient incus, @NonNull Kind kind) throws IOException {
        long held = 0;
        if (kind == Kind.IMAGES) {
            for (Map<String, Object> image : incus.images()) {
                held = Math.addExact(held, RawValues.longAt(image, "size"));
            }
        }
        return held;
    }

    /**
     * What a store's volume holds: the volume's own usage, or what the daemon lists of the store where that is more.
     *
     * AIDEV-NOTE: right after a move into a btrfs volume its usage read 3.25 GB beside 5.2 GB of images (Incus 7.3,
     * daystrom 2026-12-06): the quota group counts late, and a room judged from it alone would admit too much.
     */
    private static long heldIn(@NonNull IncusClient incus, @NonNull Kind kind, @NonNull String pool,
                               @NonNull String volume) throws IOException {
        return Math.max(usedOf(incus, pool, volume), listed(incus, kind));
    }

    /** @return a volume's room: its size less what it holds, never more than its pool's free room */
    private static @NonNull DiskSpace volumeSpace(@NonNull IncusClient incus, @NonNull Kind kind,
                                                  @NonNull String pool, @NonNull String volume) throws IOException {
        Map<String, Object> definition = incus.customVolume(pool, volume);
        if (definition == null) {
            throw new IOException("the daemon names volume " + volume + " of pool " + pool
                + ", which it does not hold");
        }
        DiskSpace poolSpace = IncusPools.space(incus, pool);
        long held = heldIn(incus, kind, pool, volume);
        Long size = IncusDefinitions.parseSizeBytes(RawValues.trimmed(RawValues.map(definition.get("config"))
            .get("size")));
        if (size == null || size <= 0) {
            // A volume without a size grows into its pool.
            return new DiskSpace(Math.max(1, Math.addExact(held, poolSpace.freeBytes())), poolSpace.freeBytes());
        }
        return new DiskSpace(size, Math.max(0, Math.min(size - Math.min(held, size), poolSpace.freeBytes())));
    }

    /** @return the folder a pool's files are in on its daemon's machine */
    private static @NonNull String poolFolder(@NonNull String directory, @NonNull String pool) {
        return directory + "/storage-pools/" + pool;
    }

    /** The Incus project every guest and volume of Hohenheim lies in, which names a custom volume's folder. */
    private static final String PROJECT = "default";

    /**
     * Where a snapshot of an instance lies on its daemon's machine, on a pool whose snapshots are folders
     * ({@link IncusPools#snapshotIsFolder}).
     *
     * AIDEV-NOTE: measured on Daystrom (Incus 7.3, btrfs, 2026-12-18): {@code containers-snapshots/<guest>/<name>}
     * holds {@code backup.yaml}, {@code metadata.yaml}, {@code templates/} and {@code rootfs/}, read only.
     *
     * @throws IOException when no server record of that name exists
     */
    public static @NonNull String instanceSnapshotFolder(@NonNull String serverName, @NonNull String pool,
                                                         @NonNull String handle, boolean machine,
                                                         @NonNull String snapshot) throws IOException {
        return poolFolder(daemonDirectoryOf(serverName), pool) + "/"
            + (machine ? "virtual-machines-snapshots" : "containers-snapshots") + "/" + handle + "/" + snapshot;
    }

    /**
     * Where a snapshot of a custom volume lies on its daemon's machine, on a pool whose snapshots are folders; the
     * volume's folder is named by its project (measured on Daystrom 2026-12-18: {@code custom-snapshots/default_<v>}).
     *
     * @throws IOException when no server record of that name exists
     */
    public static @NonNull String volumeSnapshotFolder(@NonNull String serverName, @NonNull String pool,
                                                       @NonNull String volume, @NonNull String snapshot)
            throws IOException {
        return poolFolder(daemonDirectoryOf(serverName), pool) + "/custom-snapshots/" + PROJECT + "_" + volume + "/"
            + snapshot;
    }

    /**
     * Where an instance's own files lie on its daemon's machine, on a pool whose guests are folders
     * ({@link IncusPools#snapshotIsFolder}): {@code containers/<guest>}, holding its {@code rootfs}.
     *
     * @throws IOException when no server record of that name exists
     */
    public static @NonNull String instanceFolder(@NonNull String serverName, @NonNull String pool,
                                                 @NonNull String handle, boolean machine) throws IOException {
        return poolFolder(daemonDirectoryOf(serverName), pool) + "/" + (machine ? "virtual-machines" : "containers")
            + "/" + handle;
    }

    /**
     * Where a custom volume's own files lie on its daemon's machine, on a pool whose volumes are folders: a block
     * volume's {@code root.img} (measured on Daystrom 2026-12-19: {@code custom/default_<v>/root.img}).
     *
     * @throws IOException when no server record of that name exists
     */
    public static @NonNull String volumeFolder(@NonNull String serverName, @NonNull String pool,
                                               @NonNull String volume) throws IOException {
        return poolFolder(daemonDirectoryOf(serverName), pool) + "/custom/" + PROJECT + "_" + volume;
    }

    private static @NonNull String daemonDirectoryOf(@NonNull String serverName) throws IOException {
        Row server = serverNamed(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' holds the daemon");
        }
        return IncusEndpoint.of(server).daemonDirectory();
    }

    /** @return what stays free beside what a store writes, more on the control database's filesystem */
    private static long reserveOf(boolean controller) {
        return controller ? CONTROLLER_RESERVE_BYTES : DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
    }

    /**
     * @return the folder of the control database when it is a file on the server's machine, null where it is no
     *         file (PostgreSQL) or the server is another machine
     */
    private static @Nullable String controlDatabaseOn(@NonNull Row server) {
        if (HostShell.machineOf(server) != null) {
            return null;
        }
        Path file = HohenheimDatabase.sqliteFile(HohenheimDatabase.resolution().url());
        return file == null ? null : String.valueOf(file.toAbsolutePath().normalize().getParent());
    }

    /** @return the server record of that name, null for none */
    private static @Nullable Row serverNamed(@Nullable String serverName) {
        return serverName == null ? null : Models.get(HostModel.class).findByName(serverName);
    }

    /** @return the lease key of a server's stores */
    private static @NonNull String key(@NonNull Row server) {
        return KEYS.key(server.get(HostModel.ID));
    }

    private static @NonNull Leases leases() {
        return Leases.of(Models.get(HostModel.class).getResolvedDatasource());
    }

    /** @return the refusal of a store's change, on its argument */
    private static @NonNull Violations refused(@NonNull Kind kind, @Nullable Asked asked, @NonNull Microcopy words) {
        return Violations.ofField(kind.argument(), asked == null ? "" : asked.pool() + ":" + asked.gigabytes(),
            words);
    }

    /**
     * What a server's read says of its daemon's two stores: the volume each is on with its room, or that the
     * daemon's own directory holds it (its room is measured at each import).
     */
    static @NonNull List<RecordReadLines.Line> readLines(@NonNull IncusClient incus, @NonNull AccessContext access)
            throws IOException {
        List<RecordReadLines.Line> lines = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            String named = named(incus, kind);
            Microcopy said;
            if (named == null) {
                said = HohenheimMicrocopy.STORAGE_AREA.of("incus_store_read_folder").withArg("store", kind.words());
            } else {
                int slash = named.indexOf('/');
                DiskSpace space = slash > 0 ? volumeSpace(incus, kind, named.substring(0, slash),
                    named.substring(slash + 1)) : null;
                said = HohenheimMicrocopy.STORAGE_AREA.of("incus_store_read_volume").withArg("store", kind.words())
                    .withArg("volume", named).withArg("room", space == null
                        ? HohenheimMicrocopy.STORAGE_AREA.of("room_unknown")
                        : HohenheimMicrocopy.STORAGE_AREA.of("room").withArg("free", space.freeBytes())
                            .withArg("size", space.totalBytes()));
            }
            lines.add(new RecordReadLines.Line(kind.argument(), access.text(said)));
        }
        return lines;
    }
}
