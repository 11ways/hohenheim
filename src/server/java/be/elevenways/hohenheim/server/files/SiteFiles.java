package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.home.ReadThroughStorage;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StorageReadings;
import be.elevenways.zenit.server.storage.StorageRoom;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.time.Duration;
import java.io.IOException;
import java.util.WeakHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where a static-files site that serves its own files keeps them: a folder of keys ({@code sites/<id>/}) in the
 * storage the site names, the installation's own site-files storage unless an administrator named another.
 *
 * AIDEV-NOTE: the storage is path-addressed through core's {@link StorageAdapter}: the file a person puts at
 * {@code /releases/app-1.2.dmg} is the object {@code sites/<id>/releases/app-1.2.dmg} and is served at that same path.
 * Nothing here is a database row per file, and the files never live in a folder a container owns, so the proxy reads
 * them as Hohenheim and an upload never runs anything. The limit is counted over the stored objects themselves
 * ({@link #usedBytes}), never a disk measure, so an S3 storage counts the same way.
 *
 * AIDEV-NOTE: the limit is a fact OF THE SITE ({@link StaticUpstreamKind#OWN_FILES_LIMIT_MB}), an administrator's
 * setting its manager reads but never changes (SiteManagerSettings fails closed); a site naming none takes this
 * server's default ({@code files.max_site_files_mb}) at the moment it is read. Every reader (the file manager, so the
 * panel's upload, SFTP and the file tools) asks {@link #limitBytesOf}; a save lowering it below what the files hold
 * is refused before anything is written ({@link #refuseLimitBelowUse}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class SiteFiles {

    /** The storage name of the installation's own site files, a local folder following its setting. */
    public static final String STORAGE = "hohenheim-site-files";

    /** Read by the autoload index, which loads the class and so registers the limit's save check at boot. */
    public static final Object LOADED = new Object();

    /**
     * The settings key naming the storages a site still reads the files it did not move from, newest first: written
     * by {@link SiteFileMoves} alone, never a person's setting, so no form or tool offers it.
     */
    public static final String EARLIER_STORAGES = "earlier_storages";

    /** How long a usage count is trusted before the stored objects are counted again. */
    private static final Duration USAGE_TTL = Duration.ofMinutes(1);

    /** How long a move of the site's files waits for the writes admitted before it to end ({@link #moveStarts}). */
    static final Duration MOVE_WAITS_FOR_WRITES = Duration.ofMinutes(2);

    private static final Map<Datasource, Counts> COUNTS = new WeakHashMap<>();

    private static final class Counts {
        final KeyedLocks<Integer> sites = new KeyedLocks<>();
        final Cache<Integer, Usage> usage = new Cache<>(10_000, USAGE_TTL.toMillis());
        /** The writes admitted and still in flight, per site: kept apart from the count, which may expire. */
        final Map<Integer, Reserved> reserved = new ConcurrentHashMap<>();
        /** The sites whose files are moving ({@link #moveStarts}), each with the words a new write is refused in. */
        final Map<Integer, Microcopy> moving = new ConcurrentHashMap<>();
    }

    /** What a site with no write in flight holds reserved. */
    private static final Reserved NO_WRITES = new Reserved(0, 0);

    /**
     * The writes of one site admitted and still in flight: the bytes they may add, and how many there are (a write
     * of no bytes is in flight too).
     */
    private record Reserved(long bytes, int writes) {

        Reserved plus(@NonNull Reserved other) {
            return new Reserved(this.bytes + other.bytes, this.writes + other.writes);
        }

        /** @return what is left once one write of {@code bytes} ended, null for nothing */
        @Nullable Reserved less(long bytes) {
            return this.writes <= 1 ? null : new Reserved(Math.max(0, this.bytes - bytes), this.writes - 1);
        }
    }

    /** How one admitted write ended, which decides what the count of the site's files learns. */
    private enum Ending {
        /** It landed whole: its bytes join the count. */
        LANDED,
        /** It may have changed the stored objects in another way (failed part way, an unpack): count them again. */
        CHANGED,
        /** It wrote nothing. */
        NOTHING
    }

    private static Counts counts() {
        return counts(Models.get(SiteModel.class).getResolvedDatasource());
    }

    private static Counts counts(Datasource database) {
        synchronized (COUNTS) {
            return COUNTS.computeIfAbsent(database, ignored -> new Counts());
        }
    }

    /**
     * The room one admitted write holds until it ends: {@link #landed} counts it in, {@link #changed} has the files
     * counted again, closing it otherwise gives the room back.
     *
     * AIDEV-NOTE: the end is ordered and unconditional: the count learns the write first, then its reservation is
     * given back, so an admit judged in between sees one or the other, never neither; and the reservation is given
     * back even when the site's lock cannot be taken (a failure or interrupt there), where the count is dropped
     * instead, so a site never reads full until a restart.
     */
    static final class Admitted implements AutoCloseable {

        /** What an app's volumes admit: their host's own quota bounds them. */
        static final Admitted NONE = new Admitted(null, 0, 0, 0, null);

        private final @Nullable Counts counts;
        private final int siteId;
        private final long incoming;
        private final long replaced;
        private final @Nullable Usage counted;
        private boolean done;

        private Admitted(@Nullable Counts counts, int siteId, long incoming, long replaced, @Nullable Usage counted) {
            this.counts = counts;
            this.siteId = siteId;
            this.incoming = incoming;
            this.replaced = replaced;
            this.counted = counted;
        }

        /** The write landed whole: its bytes move from the reservation into the count. */
        void landed() {
            this.end(Ending.LANDED);
        }

        /** The write may have changed the stored objects (it failed part way, or unpacked entries): count again. */
        void changed() {
            this.end(Ending.CHANGED);
        }

        @Override
        public void close() {
            this.end(Ending.NOTHING);
        }

        private void end(@NonNull Ending ending) {
            Counts counts = this.counts;
            if (counts == null || this.done) return;
            this.done = true;
            KeyedLocks.Held held = null;
            boolean learned = ending == Ending.NOTHING;
            try {
                held = counts.sites.hold(this.siteId);
                switch (ending) {
                    case LANDED -> {
                        if (this.counted != null && counts.usage.get(this.siteId) == this.counted) {
                            this.counted.bytes = Math.max(0, this.counted.bytes - this.replaced) + this.incoming;
                        } else {
                            // The count was taken again while the write ran and may have missed it: count once more.
                            counts.usage.remove(this.siteId);
                        }
                    }
                    case CHANGED -> counts.usage.remove(this.siteId);
                    case NOTHING -> { }
                }
                learned = true;
            } finally {
                try {
                    if (!learned) {
                        counts.usage.remove(this.siteId);
                    }
                    counts.reserved.computeIfPresent(this.siteId, (id, now) -> now.less(this.incoming));
                } finally {
                    if (held != null) held.close();
                }
            }
        }
    }

    /** A move of one site's files under way: every new write to the site is refused until it closes. */
    public static final class Moving implements AutoCloseable {

        private final @NonNull Counts counts;
        private final int siteId;

        private Moving(@NonNull Counts counts, int siteId) {
            this.counts = counts;
            this.siteId = siteId;
        }

        /** Idempotent. */
        @Override
        public void close() {
            this.counts.moving.remove(this.siteId);
        }
    }

    private static final class Usage {
        final List<StorageAdapter> stores;
        long bytes;

        Usage(StoredFileTree tree) throws IOException {
            this.stores = tree.stores();
            this.bytes = tree.storedBytes();
        }

        boolean covers(StoredFileTree tree) {
            List<StorageAdapter> current = tree.stores();
            if (stores.size() != current.size()) return false;
            for (int i = 0; i < stores.size(); i++) {
                if (stores.get(i) != current.get(i)) return false;
            }
            return true;
        }
    }

    static {
        SiteModel.SCHEMA.addBeforeValidateHook(SiteFiles::validateSettings);
        SiteModel.SCHEMA.addBeforeRemoveHook(context -> context.eachDoomedRow(SiteFiles::removeAllOf));
    }

    private SiteFiles() {
    }

    /** @return the folder key every file of the site is stored under, without the trailing slash */
    public static @NonNull String prefixOf(int siteId) {
        return "sites/" + siteId;
    }

    /**
     * The prefix every key of the site's files starts with: its folder and the slash, what a listing of its keys asks.
     *
     * AIDEV-NOTE: a storage lists by string prefix, so the bare folder ({@link #prefixOf}) also names
     * {@code sites/<id>0/}, another site's files; a move listing that took site 29's files with site 2's and removed
     * them from the old storage.
     */
    public static @NonNull String keysOf(int siteId) {
        return prefixOf(siteId) + "/";
    }

    /** @return whether the site's settings say it serves its own files */
    public static boolean servesOwnFiles(@Nullable Map<String, Object> settings) {
        return RawValues.isOn(settings, StaticUpstreamKind.OWN_FILES);
    }

    /** @return whether the site is a static-files site serving its own files */
    public static boolean servesOwnFiles(@NonNull Row site) {
        return StaticUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND))
            && servesOwnFiles(RawValues.map(site.get(SiteModel.SETTINGS)));
    }

    /** @return the name of the storage a site's own files live in */
    public static @NonNull String storageNameOf(@Nullable Map<String, Object> settings) {
        String named = RawValues.trimmed(settings == null ? null : settings.get(StaticUpstreamKind.STORAGE.getName()));
        return named.isEmpty() ? STORAGE : named;
    }

    /** @return the storages a site still reads the files it did not move from, newest first; none for most sites */
    public static @NonNull List<String> earlierStorageNamesOf(@Nullable Map<String, Object> settings) {
        Object stored = settings == null ? null : settings.get(EARLIER_STORAGES);
        List<String> names = new ArrayList<>();
        if (stored instanceof List<?> listed) {
            for (Object name : listed) {
                String trimmed = RawValues.trimmed(name);
                if (!trimmed.isEmpty() && !names.contains(trimmed)) {
                    names.add(trimmed);
                }
            }
        }
        return names;
    }

    /** @return every storage a site reads its own files from: the one they are kept in, then the earlier ones */
    public static @NonNull List<String> readStorageNamesOf(@Nullable Map<String, Object> settings) {
        List<String> names = new ArrayList<>(List.of(storageNameOf(settings)));
        for (String earlier : earlierStorageNamesOf(settings)) {
            if (!names.contains(earlier)) {
                names.add(earlier);
            }
        }
        return names;
    }

    /** @return the live static sites serving their own files */
    public static @NonNull List<Row> liveFileSites() {
        List<Row> serving = new ArrayList<>();
        for (Row site : Models.get(SiteModel.class).find()
                .where(SiteModel.UPSTREAM_KIND.eq(StaticUpstreamKind.ID.toString())).all()) {
            if (servesOwnFiles(site)) {
                serving.add(site);
            }
        }
        return serving;
    }

    /** @return how many live sites keep, still read or back up their own files in each storage, by its name; one read */
    public static @NonNull Map<String, Long> sitesByStorage() {
        Map<String, Long> sites = new HashMap<>();
        for (Row site : liveFileSites()) {
            Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
            Set<String> named = new LinkedHashSet<>(readStorageNamesOf(settings));
            String backups = SiteFileBackups.chosenStorageOf(settings);
            if (backups != null) named.add(backups);
            for (String name : named) {
                sites.merge(name, 1L, Long::sum);
            }
        }
        return sites;
    }

    /**
     * The storage a site's own files live in: this server's own site files, a mount its settings declare, or a storage
     * a person added (opened through the storage layer's declared source). A site that changed storage without moving
     * its files reads through to the storages it kept them in before (ReadThroughStorage.over): writes land in the new
     * one, a delete removes a file from every one of them.
     *
     * @throws Violations {@code site_files_storage_missing} when the site names a storage this host does not know
     */
    public static @NonNull StorageAdapter storageOf(@Nullable Map<String, Object> settings) {
        return storageOver(storesOf(settings));
    }

    private static List<StorageAdapter> storesOf(@Nullable Map<String, Object> settings) {
        return readStorageNamesOf(settings).stream().map(SiteFiles::storageNamed).toList();
    }

    private static StorageAdapter storageOver(List<StorageAdapter> stores) {
        return stores.size() == 1 ? stores.getFirst()
            : ReadThroughStorage.over(stores.getFirst(), stores.subList(1, stores.size()));
    }

    /**
     * @return the storage under the name, this server's own site files included
     * @throws Violations {@code site_files_storage_missing} when this host knows no storage under the name
     */
    public static @NonNull StorageAdapter storageNamed(@NonNull String named) {
        if (STORAGE.equals(named)) {
            return Storages.mountLocalFollowing(STORAGE, HohenheimSettings.Files.SITE_FILES_DIRECTORY, null);
        }
        try {
            return Storages.get(named);
        } catch (IllegalStateException unknown) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_storage_missing")
                .withArg("storage", named));
        }
    }

    /** @return the tree the proxy serves a site's own files from, under the settings it is dialled with */
    public static @NonNull StoredFileTree servedTree(int siteId, @Nullable Map<String, Object> settings) {
        List<StorageAdapter> stores = storesOf(settings);
        return new StoredFileTree(storageOver(stores), stores, prefixOf(siteId));
    }

    /**
     * The live static-files site that serves its own files.
     *
     * @throws Violations {@code site_files_off} for any other site, a trashed or absent one included
     */
    public static @NonNull Row requireSite(int siteId) {
        Row site = Models.get(SiteModel.class).findById(siteId);
        if (site == null || !servesOwnFiles(site)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_off"));
        }
        return site;
    }

    /** @return the tree of the site's own files, rooted at "/" */
    static @NonNull StoredFileTree treeOf(int siteId) {
        Row site = requireSite(siteId);
        return servedTree(siteId, RawValues.map(site.get(SiteModel.SETTINGS)));
    }

    /** At most this many files and folders are suggested for one typed path. */
    private static final int SUGGESTIONS = 20;

    /**
     * The site's own files and folders whose path starts with what was typed, read in the folder it names: folders
     * first, each ending in a slash, at most {@link #SUGGESTIONS}.
     *
     * @return nothing for a reader the Files tab would refuse, a site without its own files or a folder not there
     */
    public static @NonNull List<DataItem> suggestions(int siteId, @Nullable String typed) {
        String text = typed == null || typed.isBlank() ? "/" : typed.strip();
        text = text.startsWith("/") ? text : "/" + text;
        int slash = text.lastIndexOf('/');
        String start = text.substring(slash + 1);
        List<DataItem> items = new ArrayList<>();
        try {
            InstanceFiles.Listing listing = new InstanceFiles().list(FileRoot.site(siteId),
                slash == 0 ? "/" : text.substring(0, slash));
            for (InstanceFiles.Entry entry : listing.entries()) {
                if (items.size() == SUGGESTIONS) {
                    break;
                }
                if (entry.name().startsWith(start)) {
                    boolean folder = FilesystemNodeKind.DIRECTORY.name().equals(entry.kind());
                    items.add(DataItem.ofText(folder ? entry.path() + "/" : entry.path()));
                }
            }
        } catch (Violations refused) {
            return List.of();
        }
        return items;
    }

    /** @return the most bytes the site's own files may hold together: its own limit, else this server's default */
    public static long limitBytesOf(@Nullable Map<String, Object> settings) {
        Integer own = ownLimitMbOf(settings);
        return ByteUnit.MEGABYTE.bytes(own != null ? own
            : HohenheimSettings.positiveOrDefault(HohenheimSettings.Files.MAX_SITE_FILES_MB));
    }

    /** @return the limit the site's settings name, in MB, or null when it takes this server's default */
    public static @Nullable Integer ownLimitMbOf(@Nullable Map<String, Object> settings) {
        Integer named = settings == null ? null
            : RawValues.parsedInt(settings.get(StaticUpstreamKind.OWN_FILES_LIMIT_MB.getName()));
        return named != null && named > 0 ? named : null;
    }

    /**
     * What a reader of the site's files is told of their room: the limit, what the files hold, where they are kept
     * and how much the place keeping them has left.
     *
     * @param ownLimit  whether the site names its own limit, else it takes this server's default
     * @param place     the folder of this server's own site files, else the storage's name
     * @param freeBytes what the place keeping them has left, null when its storage cannot tell (an S3 bucket)
     */
    public record Room(long limitBytes, boolean ownLimit, long usedBytes, @NonNull String place,
                       @Nullable Long freeBytes) {

        /** @return the one sentence every reader is shown, the panel's Files tab and the file tools alike */
        public @NonNull Microcopy words() {
            Microcopy said = HohenheimMicrocopy.INSTANCE_FILES.of(this.freeBytes == null ? "site_room_unknown_free"
                    : "site_room").withArg("used", this.usedBytes).withArg("limit", this.limitBytes)
                .withArg("place", this.place).withArg("own", this.ownLimit ? "own" : "default");
            return this.freeBytes == null ? said : said.withArg("free", this.freeBytes);
        }
    }

    /** The name of a site read's line saying its own files' room. */
    public static final String ROOM_LINE = "own_files_room";

    /**
     * What a read of sites says of each one serving its own files, to a reader who may manage it: their room, in the
     * one sentence {@link Room#words} gives the file tools and the Files tab (R17 P7: the read said only
     * "own_files_limit_mb: not set" where file_read said what they hold and what is left).
     *
     * @return per site key it says something of, its line
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext reader) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        if (ids.isEmpty()) return lines;
        List<String> served = new ArrayList<>();
        for (Row site : Models.get(SiteModel.class).find().where(SiteModel.ID.in(ids)).all()) {
            int siteId = site.get(SiteModel.ID);
            if (!servesOwnFiles(site) || !HohenheimAccess.canManageSite(reader, siteId)) continue;
            Microcopy said;
            try {
                said = roomOf(siteId).words();
            } catch (IOException | Violations unreadable) {
                said = HohenheimMicrocopy.VIOLATIONS.of("site_files_storage_missing").withArg("storage",
                    storageNameOf(RawValues.map(site.get(SiteModel.SETTINGS))));
            }
            lines.put(String.valueOf(siteId), new ArrayList<>(List.of(new RecordReadLines.Line(ROOM_LINE,
                reader.text(said)))));
            served.add(String.valueOf(siteId));
        }
        // Read on a master that speaks for the reader, a site's own files go in by SFTP here, as the person themselves.
        HohenheimSftp.heldWaysIn(SiteModel.MODEL_ID, served, reader).forEach((key, way) ->
            lines.get(key).add(new RecordReadLines.Line(FILES_LINE, reader.text(way))));
        return lines;
    }

    /** The name of a held site read's line saying how its own files go in. */
    public static final String FILES_LINE = "files";

    /**
     * @return the room of the site's own files, counted as an upload counts it; a read never waits for an upload
     * @throws Violations {@code site_files_off} or {@code site_files_storage_missing}
     */
    public static @NonNull Room roomOf(int siteId) throws IOException {
        Map<String, Object> settings = RawValues.map(requireSite(siteId).get(SiteModel.SETTINGS));
        StoredFileTree tree = servedTree(siteId, settings);
        // Never waits for the site's lock: the count an upload keeps when there is one, else the stored objects,
        // kept as the count only when no reservation is being judged at that moment.
        Counts counts = counts();
        Usage known = counts.usage.get(siteId);
        long used;
        if (known != null && known.covers(tree)) {
            used = known.bytes;
        } else {
            try (var held = counts.sites.tryHold(siteId)) {
                used = held != null ? usedBytes(counts, tree, siteId).bytes : tree.storedBytes();
            }
        }
        String storage = storageNameOf(settings);
        Long free = StorageReadings.room(storageNamed(storage)).map(StorageRoom::freeBytes).orElse(null);
        String place = STORAGE.equals(storage) ? Path.of(Objects.requireNonNull(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Files.SITE_FILES_DIRECTORY), "the site files folder has a default"))
            .toAbsolutePath().normalize().toString() : storage;
        return new Room(limitBytesOf(settings), ownLimitMbOf(settings) != null, used, place, free);
    }

    /** @return the folder of this machine the site's own files are written to, null when their storage is none */
    public static @Nullable Path folderOf(@NonNull Row site) {
        String named = storageNameOf(RawValues.map(site.get(SiteModel.SETTINGS)));
        if (STORAGE.equals(named)) {
            return Storages.localDirectory(HohenheimSettings.Files.SITE_FILES_DIRECTORY).toAbsolutePath().normalize();
        }
        Row storage = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(named)).first();
        return storage == null ? null : AreaStorages.folderOf(storage);
    }

    /**
     * The bytes the site's files hold now, counted over its stored objects at most once a minute.
     *
     * AIDEV-NOTE: a landed put changes the count in place under the site's lock, never renewing its lifetime; a count
     * taken again while a put ran is dropped when it lands, so the next check counts the committed objects.
     */
    private static Usage usedBytes(Counts counts, StoredFileTree tree, int siteId) throws IOException {
        Usage known = counts.usage.get(siteId);
        if (known == null || !known.covers(tree)) {
            known = new Usage(tree);
            counts.usage.set(siteId, known);
        }
        return known;
    }

    /**
     * Refuses a write that would take the site's files past the site's limit, else reserves its room until the
     * returned admission ends; THE gate's refusals first ({@link #refuseWhileMoving}).
     *
     * AIDEV-NOTE: the site's lock covers this check and the reservation only, never the transfer, extract, pack or
     * storage move that follows (the audit of 2026-12-12 held it for whole uploads). Two puts at once are judged
     * together through the reservations, and a person's own uploads never recount the stored objects.
     *
     * @param replaced the size of the stored object the write replaces, 0 for none
     * @throws Violations {@code site_files_full}, naming the limit, what the files would hold after it and who raises
     *         it; or the gate's words
     */
    static @NonNull Admitted requireRoom(StoredFileTree tree, int siteId, long incoming, long replaced)
            throws IOException {
        Row site = requireSite(siteId);
        long limit = limitBytesOf(RawValues.map(site.get(SiteModel.SETTINGS)));
        Counts counts = counts();
        try (var held = counts.sites.hold(siteId)) {
            refuseWhileMoving(counts, site, siteId);
            Usage used = usedBytes(counts, tree, siteId);
            if (replaced > used.bytes) {
                // An outside write made even the one object larger than the last count.
                counts.usage.remove(siteId);
                used = usedBytes(counts, tree, siteId);
            }
            long inFlight = counts.reserved.getOrDefault(siteId, NO_WRITES).bytes();
            long remaining = Math.max(0, used.bytes + inFlight - replaced);
            long after = incoming > Long.MAX_VALUE - remaining ? Long.MAX_VALUE : remaining + incoming;
            if (after > limit) {
                // What the files would hold after it, never what they hold beside the upload: two sizes of nearly one
                // magnitude read as one size spelled twice (R17 P8: "585.9 KB ... of which 586 KB is used").
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_full").withArg("bytes", limit)
                    .withArg("after", after).withArg("incoming", incoming));
            }
            counts.reserved.merge(siteId, new Reserved(incoming, 1), Reserved::plus);
            return new Admitted(counts, siteId, incoming, replaced, used);
        }
    }

    /**
     * Admits a change of the site's files that adds no bytes (a rename, a delete, a folder, a file's mode or time):
     * THE gate's refusals ({@link #refuseWhileMoving}), then held as a write in flight until the admission ends, so a
     * move of its files waits for it as it waits for an upload.
     *
     * @throws Violations in the gate's words
     */
    static @NonNull Admitted admitChange(int siteId) {
        Row site = requireSite(siteId);
        Counts counts = counts();
        try (var held = counts.sites.hold(siteId)) {
            refuseWhileMoving(counts, site, siteId);
            counts.reserved.merge(siteId, new Reserved(0, 1), Reserved::plus);
            return new Admitted(counts, siteId, 0, 0, null);
        }
    }

    /**
     * THE gate every change of a site's own files passes, whatever asks it (the panel, SFTP, the file tools, a move of
     * its files to another storage): refused in the words of the move while the address moves to another server or
     * still arrives here (its record's facts, SiteMoveFacts, a restart included), and while a move of its files runs
     * ({@link #moveStarts}). A read never passes it, so it never waits. Asked under the site's lock.
     *
     * @param site the site's record, null for none
     * @throws Violations {@code move_address_uploads_held}, {@code move_server_arriving}, or the running move's words
     */
    private static void refuseWhileMoving(@NonNull Counts counts, @Nullable Row site, int siteId) {
        Microcopy refused = whileMoving(counts, site, siteId);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    /**
     * THE gate's words for a change of the site's files now ({@link #refuseWhileMoving}), read without a hold: an
     * operation's availability, so a file tool on a moving address is refused in the move's words before it waits for
     * the record the move holds. The gate itself still judges the change under the site's lock.
     *
     * @return the words, null while the gate admits a change
     */
    public static @Nullable Microcopy refusalWhileMoving(@NonNull Row site) {
        return whileMoving(counts(), site, site.get(SiteModel.ID));
    }

    private static @Nullable Microcopy whileMoving(@NonNull Counts counts, @Nullable Row site, int siteId) {
        // An address moving away takes no change the archive lacks; a landing taken back takes its files with it.
        Microcopy inMove = site == null ? null : SiteMoveFacts.inMove(site, "move_address_uploads_held");
        // Never a write the move would leave behind in the storage it switches away from.
        return inMove != null ? inMove : counts.moving.get(siteId);
    }

    /**
     * Announces a move of the site's files: from now on every new write to the site is refused in words, and the
     * writes admitted before it are waited for, so none lands in the storage the move switches away from after its
     * last look there. Page reads never wait.
     *
     * @return the move's announcement, to close once the move ended (switched or not)
     * @throws Violations {@code site_files_moving} when another move of the site runs, or {@code site_files_move_busy}
     *         when the writes admitted before it did not end within {@link #MOVE_WAITS_FOR_WRITES}: nothing moved
     */
    static @NonNull Moving moveStarts(int siteId) {
        return moveStarts(siteId, HohenheimMicrocopy.VIOLATIONS.of("site_files_moving"));
    }

    /**
     * {@link #moveStarts(int)} for a move whose words differ: the move of the address to another server names that
     * server ({@code refusal}).
     */
    public static @NonNull Moving moveStarts(int siteId, @NonNull Microcopy refusal) {
        Counts counts = counts();
        Row site = Models.get(SiteModel.class).find().noCache().where(SiteModel.ID.eq(siteId)).first();
        try (var held = counts.sites.hold(siteId)) {
            // THE gate: a move of files the address's move to another server holds is refused in that move's words.
            refuseWhileMoving(counts, site, siteId);
            counts.moving.put(siteId, refusal);
        }
        Moving moving = new Moving(counts, siteId);
        try {
            Pace.sleep(MOVE_WAITS_FOR_WRITES, () -> !counts.reserved.containsKey(siteId));
        } catch (InterruptedException interrupted) {
            moving.close();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the move of site " + siteId
                + " waited for its writes; nothing moved", interrupted);
        }
        if (counts.reserved.containsKey(siteId)) {
            moving.close();
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_move_busy"));
        }
        return moving;
    }

    /** Judge both settings against the same locked row, including a stale full save with no setter history. */
    private static void validateSettings(SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || context.isCreate()) return;
        boolean settings = context.isWrittenOnly() ? row.isWritten(SiteModel.SETTINGS) : row.has(SiteModel.SETTINGS);
        boolean kind = context.isWrittenOnly() ? row.isWritten(SiteModel.UPSTREAM_KIND) : row.has(SiteModel.UPSTREAM_KIND);
        if (!settings && !kind) return;
        Datasource database = context.resolvedDatasource();
        Row stored = Db.supply(database, () -> StoredRows.lockedOf(Models.get(SiteModel.class), row));
        if (stored == null) return;
        Map<String, Object> before = RawValues.map(stored.get(SiteModel.SETTINGS));
        Map<String, Object> after = settings ? RawValues.map(row.get(SiteModel.SETTINGS)) : before;
        boolean wasOwn = servesOwnFiles(stored);
        boolean nowOwn = StaticUpstreamKind.ID.toString().equals((kind ? row : stored).get(SiteModel.UPSTREAM_KIND))
            && servesOwnFiles(after);
        boolean changed = wasOwn != nowOwn || (wasOwn && (!storageNameOf(before).equals(storageNameOf(after))
            || !Objects.equals(ownLimitMbOf(before), ownLimitMbOf(after))));
        if (changed) {
            // Waits for a reservation in progress (a moment, never an upload's transfer) and holds the site until the
            // save ends, so no upload is judged against the settings this save replaces.
            KeyedLocks.Held guard = counts(database).sites.hold(stored.get(SiteModel.ID));
            try {
                database.afterTransaction(guard::close);
            } catch (RuntimeException | Error failure) {
                guard.close();
                throw failure;
            }
        }
        if (settings) SiteFileMoves.keepEarlier(row, stored, after);
        if (wasOwn && nowOwn) refuseLimitBelowUse(stored.get(SiteModel.ID), before, after);
    }

    /**
     * A save that names a limit below what the site's files hold is refused on that setting, before anything is
     * written; a save leaving the limit as it was is never judged, so a site over a lowered default keeps saving.
     *
     * @throws Violations {@code site_files_limit_below_use}
     */
    private static void refuseLimitBelowUse(int siteId, Map<String, Object> before, Map<String, Object> after) {
        long limit = limitBytesOf(after);
        if (limit >= limitBytesOf(before)) return;
        long used;
        try {
            // An upload admitted but still in flight is not stored yet: its reservation counts as held.
            used = servedTree(siteId, before).storedBytes()
                + counts().reserved.getOrDefault(siteId, NO_WRITES).bytes();
        } catch (IOException unreadable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_storage_missing")
                .withArg("storage", storageNameOf(before)));
        }
        if (used > limit) {
            throw Violations.ofField("settings." + StaticUpstreamKind.OWN_FILES_LIMIT_MB.getName(),
                ownLimitMbOf(after), HohenheimMicrocopy.VIOLATIONS.of("site_files_limit_below_use")
                    .withArg("limit", limit).withArg("used", used));
        }
    }

    /** Forgets the counted usage of a site whose files changed. */
    static void forget(int siteId) {
        counts().usage.remove(siteId);
    }

    /**
     * Removes every file a site keeps, from each storage it reads them from, once its row is removed for good; a trashed
     * site keeps them, so its restore brings them back.
     *
     * AIDEV-NOTE: two steps, so a purge never loses files while the site survives: before the row goes, each storage is
     * listed, and one that cannot be read refuses the purge in words with nothing removed (R17 P6: never "deleted for
     * good" with files left on disk); the files are removed only once the purge commits, as storage deletes cannot roll
     * back with it. A removal failing after the commit is kept on this installation's own server (LeftSiteFiles), named
     * on its page and read, and reaches every administrator's inbox naming the site, the storage, the folder its files
     * still occupy and the call that removes them, so nothing is left on disk unknown. A storage this host no longer
     * knows by name is skipped: nothing kept there is reachable from here.
     *
     * @throws Violations {@code site_files_remove_failed}
     */
    private static void removeAllOf(@NonNull Row site) {
        int siteId = site.get(SiteModel.ID);
        String siteName = String.valueOf((Object) site.get(SiteModel.NAME));
        Map<String, StorageAdapter> doomed = new LinkedHashMap<>();
        for (String name : readStorageNamesOf(RawValues.map(site.get(SiteModel.SETTINGS)))) {
            StorageAdapter storage;
            try {
                storage = storageNamed(name);
            } catch (Violations unknown) {
                continue;
            }
            try {
                storage.list(keysOf(siteId));
                doomed.put(name, storage);
            } catch (StorageException failed) {
                Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_remove_failed")
                    .withArg("storage", name));
                refused.initCause(failed);
                throw refused;
            }
        }
        Counts counts = counts();
        Models.get(SiteModel.class).getResolvedDatasource().afterCommit(() -> {
            doomed.forEach((name, storage) -> {
                // Never wait on a file writer inside the purge transaction. Re-list after commit for late puts.
                try (var held = counts.sites.hold(siteId)) {
                    counts.usage.remove(siteId);
                    for (String key : storage.list(keysOf(siteId))) storage.deleteIfExists(key);
                    storage.deleteFolder(prefixOf(siteId));
                } catch (RuntimeException failed) {
                    Blast.log("SITE FILES: the files of purged site", siteId, "could not all be removed from",
                        name, prefixOf(siteId) + ":", failed.getMessage());
                    String reason = Objects.requireNonNullElse(failed.getMessage(), failed.getClass().getSimpleName());
                    Microcopy body;
                    try {
                        Row server = LeftSiteFiles.keep(name, siteId, siteName);
                        body = HohenheimMicrocopy.ALERT.of("site_files_leftover_body")
                            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
                            .withArg("code", LeftSiteFiles.codeOf(server));
                    } catch (RuntimeException unkept) {
                        Blast.log("SITE FILES: the folder", prefixOf(siteId), "left in", name, "could not be kept:",
                            unkept.getMessage());
                        body = HohenheimMicrocopy.ALERT.of("site_files_leftover_unkept_body");
                    }
                    Alerts.trySend(NotificationEvents.SITE_FILES_LEFTOVER, Alerts.about(SiteModel.MODEL_ID, siteId),
                        HohenheimMicrocopy.ALERT.of("site_files_leftover_subject").withArg("name", siteName),
                        body.withArg("name", siteName).withArg("storage", name).withArg("folder", prefixOf(siteId))
                            .withArg("reason", reason));
                }
            });
        });
    }
}
