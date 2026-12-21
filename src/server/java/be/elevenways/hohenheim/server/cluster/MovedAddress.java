package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.cms.DeleteImpact;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.code.RecordCodeKinds;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StoredObject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import java.util.function.UnaryOperator;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * What a move between servers does of an address of its own (a site serving no app) where it differs from an app:
 * what refuses it before it starts, the files it serves read from every storage it reads them from, packed into the
 * move's archive, and landed in the receiving server's own site-files place, every file counted and checked.
 *
 * AIDEV-NOTE: the server it leaves writes nothing of its files and asks no room for them: the reason to move an
 * address is usually that its server is full. Its archive is packed twice straight from the storages
 * ({@link #outgoing}), once into a measure (its exact size and sha256, which the transfer's open and landing order
 * name) and once into the transfer as it is sent; both packs write the same bytes (one IV, one moment on every entry,
 * each file fed to the zip in whole buffers), and bytes other than the measured ones are refused before the landing
 * is ordered (OutgoingArchive.sendTo). It costs every file read twice there. The receiving server stages the archive
 * once and keeps no plain copy: it reads it once to the end, so the cipher's tag, every file's size and checksum and
 * the count and bytes the source named are verified before anything is made, and once to put each file in place
 * ({@link #land}); BackupCipher.decrypting's own rule.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedAddress {

    /** What the archive of an address starts with, so no other artifact opens as one. */
    static final byte[] MAGIC = {'H', 'I', 'A', '1'};

    /** The archive's first entry: the carry and the files it holds, by path and size. */
    static final String FACTS_ENTRY = "address.dry";

    /** The prefix of each file's entry, followed by its path under the site's own files. */
    static final String FILES_PREFIX = "files/";

    /** The archive's last entry: each file's sha256 by path, known only once it streamed by. */
    static final String SUMS_ENTRY = "sums.dry";

    /** The plan's and the archive's key of how many files the address serves. */
    static final String FILE_COUNT = "file_count";

    /** The plan's and the archive's key of how many bytes those files hold. */
    static final String FILE_BYTES = "file_bytes";

    /**
     * What this server counts free of what its disk says: the disk's own number; a test shrinks it to prove the
     * refusals' words without filling a disk, and that the server an address leaves asks no room.
     */
    static volatile LongUnaryOperator freeSeen = LongUnaryOperator.identity();

    /** Test seam: what each file's bytes pass through as they are packed, in the measure and in the send alike. */
    static volatile UnaryOperator<InputStream> packing = UnaryOperator.identity();

    /** Test seam: what each file's bytes pass through on their way into this server's place as an address lands. */
    static volatile UnaryOperator<InputStream> landing = UnaryOperator.identity();

    /** The points of an address's retire a test can break it at, each told once its step is done. */
    enum Retired {
        /** Its record is out of service (in the trash); its files are not removed yet. */
        OUT_OF_SERVICE,
        /** Its files are removed; its certificates and codes are not given up yet. */
        FILES_REMOVED
    }

    /** Test seam: told at each point of an address's retire ({@link Retired}). */
    static volatile Consumer<Retired> retiring = step -> {
    };

    /** Test seam: told of each file's key before an address's retire removes it. */
    static volatile Consumer<String> removing = key -> {
    };

    private MovedAddress() {
    }

    /** @return whether the code has the shape of an address's (a site's) code, whatever this server holds of it */
    static boolean namesAddress(@NonNull String code) {
        return RecordCodeKinds.allocatedOf(code) == SiteModel.CODE;
    }

    /** The prefix of each file's entry of an address that goes along: followed by its code and the file's path. */
    static final String SHARERS_PREFIX = "sharers/";

    /**
     * One file an address serves: its path under the site's own files, the storage it is read from and its size.
     *
     * @param sharer the code of the address holding it when it goes along with another one (MovedSharers); empty for
     *               a file of the address the move was asked for
     */
    record Listed(@NonNull String path, @NonNull StorageAdapter storage, @NonNull String key, long size,
                  @NonNull String sharer) {
    }

    /**
     * A file's place in the archive of a move.
     *
     * AIDEV-NOTE: a file of the address the move was asked for is spelled as an archive of one address always was, so
     * a build that knows no address going along lands it; a path starts with no slash, so no key of the others meets
     * one of its.
     */
    private record Place(@NonNull String sharer, @NonNull String path) {

        /** @return its key in the archive's sizes and sums */
        @NonNull String key() {
            return this.sharer.isEmpty() ? this.path : "/" + this.sharer + "/" + this.path;
        }

        @NonNull String entry() {
            return this.sharer.isEmpty() ? FILES_PREFIX + this.path
                : SHARERS_PREFIX + this.sharer + "/" + this.path;
        }

        /** @return the place an entry names, null for an entry of no file; one outside an address's files is refused */
        static @Nullable Place of(@NonNull String entry) throws IOException {
            if (entry.startsWith(FILES_PREFIX)) {
                return new Place("", pathOf(entry, entry.substring(FILES_PREFIX.length())));
            }
            if (!entry.startsWith(SHARERS_PREFIX)) {
                return null;
            }
            String named = pathOf(entry, entry.substring(SHARERS_PREFIX.length()));
            int code = named.indexOf('/');
            if (code < 0) {
                throw new IOException("The archive names a file of no address: " + entry);
            }
            return new Place(named.substring(0, code), named.substring(code + 1));
        }
    }

    /**
     * Refuses an address that cannot move to another server, in words naming it and what to do, before anything of
     * the move starts ({@link #unmovable}).
     *
     * @throws Violations naming the first reason
     */
    static void refuseBeforeStart(@NonNull Row site) {
        Microcopy why = unmovable(site);
        if (why != null) {
            throw Violations.ofForm(why);
        }
    }

    /**
     * @return why the address cannot move to another server, naming it and what to do: one serving an app (it moves
     *         with its app), one serving a folder of this host, the panel's own; null when it can
     */
    static @Nullable Microcopy unmovable(@NonNull Row site) {
        String name = String.valueOf((Object) site.get(SiteModel.NAME));
        Integer appId = site.get(SiteModel.INSTANCE_ID);
        if (appId != null) {
            Row app = Models.get(InstanceModel.class).findById(appId);
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_serves_app")
                .withArg("name", name).withArg("app", app == null ? String.valueOf(appId)
                    : String.valueOf((Object) app.get(InstanceModel.NAME)));
        }
        Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
        if (StaticUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND))
                && !SiteFiles.servesOwnFiles(settings)) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_host_folder")
                .withArg("name", name).withArg("folder", String.valueOf(settings.get(
                    StaticUpstreamKind.ROOT_PATH.getName())));
        }
        String panel = DeleteImpact.adminHostnameOfSite(site.get(SiteModel.ID), null);
        return panel == null ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_panel")
            .withArg("name", name).withArg("host", panel);
    }

    /**
     * @param group the address the move was asked for, then those that go along with it
     * @return {@link #files(Row)} of each, those of the others under their codes
     * @throws IOException when a storage cannot be listed
     */
    static @NonNull List<Listed> files(@NonNull List<Row> group) throws IOException {
        List<Listed> files = new ArrayList<>(files(group.getFirst()));
        for (Row sharer : group.subList(1, group.size())) {
            String code = MovedSharers.codeOf(sharer);
            for (Listed file : files(sharer)) {
                files.add(new Listed(file.path(), file.storage(), file.key(), file.size(), code));
            }
        }
        return files;
    }

    /**
     * @return every file the address serves, read from each storage it reads them from, newest first: a path kept in
     *         two of them is the newest one's, as a visitor is served it; none for a site without its own files
     * @throws IOException when a storage cannot be listed
     */
    static @NonNull List<Listed> files(@NonNull Row site) throws IOException {
        int siteId = site.get(SiteModel.ID);
        Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
        if (!SiteFiles.servesOwnFiles(site)) {
            return List.of();
        }
        String keys = SiteFiles.keysOf(siteId);
        Map<String, Listed> listed = new LinkedHashMap<>();
        for (String name : SiteFiles.readStorageNamesOf(settings)) {
            StorageAdapter storage = SiteFiles.storageNamed(name);
            List<StoredObject> objects;
            try {
                objects = storage.objects(keys);
            } catch (RuntimeException unlisted) {
                throw new IOException("The storage " + name + " could not be listed", unlisted);
            }
            for (StoredObject object : objects) {
                String path = object.key().substring(keys.length());
                if (!path.isEmpty() && !path.endsWith("/")) {
                    listed.putIfAbsent(path, new Listed(path, storage, object.key(), object.size(), ""));
                }
            }
        }
        return List.copyOf(listed.values());
    }

    /** @return the bytes the files hold */
    static long bytesOf(@NonNull List<Listed> files) {
        long bytes = 0;
        for (Listed file : files) {
            bytes = Math.addExact(bytes, file.size());
        }
        return bytes;
    }

    /**
     * Refuses a landing this server cannot stage or hold the files of, with the numbers: the staging disk takes the
     * archive once beside the backups' reserve, and the site-files place takes the files too (both from one disk when
     * they share it). The server the address leaves needs no room for them: it sends them from where they are stored.
     *
     * @throws Violations {@code move_address_room}
     */
    static void requireRoom(long bytes) {
        Path staging = InstanceBackups.stagingRoot();
        long archive = Math.addExact(bytes, DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
        try {
            Files.createDirectories(staging);
            FileStore stagingStore = Files.getFileStore(staging);
            long stagingFree = free(stagingStore);
            FileStore placeStore = placeStore();
            if (placeStore.equals(stagingStore)) {
                refuseRoom(stagingFree, Math.addExact(archive, bytes));
            } else {
                refuseRoom(stagingFree, archive);
                refuseRoom(free(placeStore), bytes);
            }
        } catch (IOException unreadable) {
            refuseRoom(0, archive);
        }
    }

    /**
     * Refuses the landing of files the site-files place here cannot hold beside the reserve, with the numbers: its
     * archive is staged already, so only the files count now. The ticket judged the count the source named then; an
     * upload admitted before the source's last look at its files is in the archive, never in that count.
     *
     * @throws Violations {@code move_address_room}
     */
    static void requireRoomForFiles(long bytes) {
        long needed = Math.addExact(bytes, DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
        try {
            refuseRoom(free(placeStore()), needed);
        } catch (IOException unreadable) {
            refuseRoom(0, needed);
        }
    }

    /** @return the disk of this server's own site-files place, made when it is not there yet */
    private static @NonNull FileStore placeStore() throws IOException {
        Path place = Path.of(Objects.requireNonNull(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Files.SITE_FILES_DIRECTORY), "the site files folder has a default"));
        Files.createDirectories(place);
        return Files.getFileStore(place);
    }

    private static long free(@NonNull FileStore store) throws IOException {
        return freeSeen.applyAsLong(store.getUsableSpace());
    }

    private static void refuseRoom(long free, long needed) {
        if (needed > free) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_room")
                .withArg("server", LinkedServers.ownName()).withArg("free", Math.max(free, 0))
                .withArg("needed", needed));
        }
    }

    /**
     * @param changed what a file changed between the move's last look and its send is said in
     * @return the address's archive, encrypted under the move's keys and measured, never written here: packed again
     *         from its storages as it is sent ({@link #pack}), byte for byte the measured one or refused in
     *         {@code changed}
     * @param moved what lands beside the files: the code and the sites' carry
     */
    static @NonNull OutgoingArchive outgoing(@NonNull BackupKeys keys, @NonNull Map<String, Object> moved,
                                             @NonNull List<Listed> files, @NonNull Microcopy changed)
            throws IOException {
        BackupCipher.Repeatable cipher = BackupCipher.repeatable(MAGIC, keys);
        String source = "the archive of " + moved.get("code");
        // One moment on every entry of both packs: an entry otherwise carries the moment it was packed at.
        long packedAt = Now.instant().toEpochMilli();
        BackupCipher.Plaintext plaintext = plain -> pack(plain, moved, files, packedAt);
        return OutgoingArchive.measured((out, leaving) -> {
            if (leaving) {
                cipher.leave(out, source, plaintext);
            } else {
                cipher.measure(out, plaintext);
            }
        }, changed);
    }

    /**
     * Packs the address into {@code plain}: its carry and file list first, each file as it streams from its storage,
     * then each file's sha256; nothing is held beside one buffer of a file. The same files give the same bytes.
     *
     * @param packedAt the moment every entry carries
     * @throws OutgoingArchive.Changed when a file's size is not the one listed
     * @throws IOException             when a file cannot be read
     */
    static void pack(@NonNull OutputStream plain, @NonNull Map<String, Object> moved,
                     @NonNull List<Listed> files, long packedAt) throws IOException {
        Map<String, Object> facts = new LinkedHashMap<>(moved);
        List<Map<String, Object>> listed = new ArrayList<>();
        for (Listed file : files) {
            // Named by its address only when that goes along, so an archive of one address is as it always was.
            listed.add(file.sharer().isEmpty() ? Map.of("path", file.path(), "size", file.size())
                : Map.of("path", file.path(), "size", file.size(), "sharer", file.sharer()));
        }
        facts.put("files", listed);
        facts.put(FILE_COUNT, files.size());
        facts.put(FILE_BYTES, bytesOf(files));
        Unclosed sink = new Unclosed(plain);
        ZipOutputStream zip = new ZipOutputStream(sink);
        boolean packed = false;
        try {
            zip.setLevel(Deflater.BEST_SPEED);
            zip.putNextEntry(entry(FACTS_ENTRY, packedAt));
            zip.write(Zenit.DRY.toJson(facts).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            Map<String, Object> sums = new LinkedHashMap<>();
            byte[] buffer = new byte[PACK_BUFFER_BYTES];
            for (Listed file : files) {
                Place place = new Place(file.sharer(), file.path());
                zip.putNextEntry(entry(place.entry(), packedAt));
                MessageDigest digest = sha256();
                long size = 0;
                try (InputStream stored = file.storage().get(file.key());
                     InputStream in = new DigestInputStream(packing.apply(stored), digest)) {
                    // Whole buffers, however the storage hands its bytes out: the compression sees the same writes
                    // in both packs, so it writes the same bytes.
                    for (int read = in.readNBytes(buffer, 0, buffer.length); read > 0;
                         read = in.readNBytes(buffer, 0, buffer.length)) {
                        zip.write(buffer, 0, read);
                        size += read;
                    }
                }
                if (size != file.size()) {
                    throw new OutgoingArchive.Changed("The file " + file.path() + " changed size while it was packed");
                }
                zip.closeEntry();
                sums.put(place.key(), HexFormat.of().formatHex(digest.digest()));
            }
            zip.putNextEntry(entry(SUMS_ENTRY, packedAt));
            zip.write(Zenit.DRY.toJson(sums).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.finish();
            packed = true;
        } finally {
            // The zip's own deflater ends only as it closes; a failed pack writes nothing more into plain as it does.
            if (!packed) {
                sink.cut();
            }
            zip.close();
        }
    }

    /** The stream a pack writes into, never closed by the zip's close and, once cut, dropping what is written. */
    private static final class Unclosed extends OutputStream {

        private final @NonNull OutputStream out;
        private boolean cut;

        Unclosed(@NonNull OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int value) throws IOException {
            if (!this.cut) {
                this.out.write(value);
            }
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            if (!this.cut) {
                this.out.write(bytes, offset, length);
            }
        }

        @Override
        public void flush() throws IOException {
            if (!this.cut) {
                this.out.flush();
            }
        }

        @Override
        public void close() {
            // The stream given stays open: its writer ends it.
        }

        void cut() {
            this.cut = true;
        }
    }

    /** How much of a file the pack reads and compresses at once. */
    private static final int PACK_BUFFER_BYTES = 64 * 1024;

    /** @return an entry of that name carrying {@code packedAt} */
    private static @NonNull ZipEntry entry(@NonNull String name, long packedAt) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(packedAt);
        return entry;
    }

    /** What a whole read of an archive verified: the carry, the files by their key with their size and sha256. */
    record Verified(@NonNull Map<String, Object> moved, @NonNull Map<String, Long> sizes,
                    @NonNull Map<String, String> sums, long bytes) {
    }

    /**
     * Reads the archive to its end, keeping nothing: the cipher's tag, every listed file present with its size and
     * sha256, nothing beside them, and the count and bytes the source named at the ticket.
     *
     * @throws IOException naming what does not hold
     */
    static @NonNull Verified verify(@NonNull Path archive, @NonNull BackupKeys keys, @NonNull String code)
            throws IOException {
        Map<String, Object> moved = null;
        Map<String, Object> sums = null;
        Map<String, Long> sizes = new LinkedHashMap<>();
        Map<String, String> seen = new LinkedHashMap<>();
        try (InputStream encrypted = Files.newInputStream(archive);
             InputStream plain = BackupCipher.decrypting(MAGIC, encrypted, "the archive of " + code, keys)) {
            ZipInputStream zip = new ZipInputStream(plain);
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                Place place = Place.of(entry.getName());
                if (FACTS_ENTRY.equals(entry.getName())) {
                    moved = map(zip.readAllBytes());
                } else if (SUMS_ENTRY.equals(entry.getName())) {
                    sums = map(zip.readAllBytes());
                } else if (place != null) {
                    MessageDigest digest = sha256();
                    long size = new DigestInputStream(zip, digest).transferTo(OutputStream.nullOutputStream());
                    sizes.put(place.key(), size);
                    seen.put(place.key(), HexFormat.of().formatHex(digest.digest()));
                } else {
                    throw new IOException("The archive holds an entry no address carries: " + entry.getName());
                }
            }
            plain.transferTo(OutputStream.nullOutputStream());
        }
        if (moved == null || sums == null || !code.equals(moved.get("code"))) {
            throw new IOException("The archive carries another address than its ticket, or no list of its files");
        }
        long total = 0;
        for (Object file : moved.get("files") instanceof List<?> files ? files : List.of()) {
            if (!(file instanceof Map<?, ?> listed) || !(listed.get("path") instanceof String path)
                    || !(listed.get("size") instanceof Number size)) {
                throw new IOException("The archive's list of files is not readable");
            }
            String key = new Place(listed.get("sharer") instanceof String sharer ? sharer : "", path).key();
            if (!Objects.equals(sizes.get(key), size.longValue()) || !Objects.equals(seen.get(key), sums.get(key))) {
                throw new IOException("The file " + key + " did not arrive as it was sent");
            }
            total = Math.addExact(total, size.longValue());
        }
        long count = moved.get(FILE_COUNT) instanceof Number number ? number.longValue() : -1;
        long bytes = moved.get(FILE_BYTES) instanceof Number number ? number.longValue() : -1;
        if (sizes.size() != count || seen.size() != sums.size() || total != bytes) {
            throw new IOException("The archive holds " + sizes.size() + " files of " + total + " bytes; " + count
                + " files of " + bytes + " bytes were named");
        }
        return new Verified(moved, Map.copyOf(sizes), Map.copyOf(seen), total);
    }

    /**
     * Puts every file of a verified archive in this server's own site files of the landed site it is of, each
     * digested as it is put and held to the sha256 the archive's whole read verified, then counts what that place
     * holds of them: exactly the files and bytes verified.
     *
     * @param code   the code of the address the move was asked for, whose files the archive names by no code
     * @param sites  every landed site by its code
     * @param before told before each file is put, so a landing told to take itself back stops there
     * @throws IOException when a file did not land whole and unchanged, or the place holds other than what was sent
     */
    static void land(@NonNull Path archive, @NonNull BackupKeys keys, @NonNull Verified verified,
                     @NonNull String code, @NonNull Map<String, Integer> sites,
                     @NonNull Consumer<String> before) throws IOException {
        StorageAdapter storage = SiteFiles.storageNamed(SiteFiles.STORAGE);
        try (InputStream encrypted = Files.newInputStream(archive);
             InputStream plain = BackupCipher.decrypting(MAGIC, encrypted, "the archive of the landed address",
                 keys)) {
            ZipInputStream zip = new ZipInputStream(plain);
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                Place place = Place.of(entry.getName());
                if (place == null) {
                    continue;
                }
                Integer siteId = sites.get(place.sharer().isEmpty() ? code : place.sharer());
                if (siteId == null) {
                    throw new IOException("The archive holds a file of an address it does not carry: " + entry.getName());
                }
                before.accept(place.key());
                MessageDigest digest = sha256();
                InputStream put = new DigestInputStream(landing.apply(new FilterInputStream(zip) {
                    @Override
                    public void close() {
                        // The entry's stream ends here; the archive's stream stays open for the next entry.
                    }
                }), digest);
                storage.put(SiteFiles.keysOf(siteId) + place.path(), put, PutOptions.NONE);
                put.transferTo(OutputStream.nullOutputStream());
                if (!HexFormat.of().formatHex(digest.digest()).equals(verified.sums().get(place.key()))) {
                    throw new IOException("The file " + place.key() + " did not land as it was sent");
                }
            }
            plain.transferTo(OutputStream.nullOutputStream());
        }
        long count = 0;
        long bytes = 0;
        for (Map.Entry<String, Integer> site : sites.entrySet()) {
            String prefix = SiteFiles.keysOf(site.getValue());
            String sharer = site.getKey().equals(code) ? "" : site.getKey();
            for (StoredObject object : storage.objects(prefix)) {
                String key = new Place(sharer, object.key().substring(prefix.length())).key();
                if (!Objects.equals(verified.sizes().get(key), object.size())) {
                    throw new IOException("The file " + key + " is not held here as it was sent");
                }
                count++;
                bytes += object.size();
            }
        }
        if (count != verified.sizes().size() || bytes != verified.bytes()) {
            throw new IOException("This server holds " + count + " files of " + bytes + " bytes of the address; "
                + verified.sizes().size() + " files of " + verified.bytes() + " bytes were sent");
        }
    }

    /**
     * Removes the files the address kept here, from every storage it read them from: its copy is the one on the
     * server it moved to, and the room it held is why it moved. Asked again, it removes what one before left.
     *
     * @return the words of a storage that kept some of them (the retire stays unfinished), null when every one went
     */
    static @Nullable Microcopy removeFiles(@NonNull Row site) {
        int siteId = site.get(SiteModel.ID);
        Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
        for (String name : SiteFiles.readStorageNamesOf(settings)) {
            try {
                StorageAdapter storage = SiteFiles.storageNamed(name);
                for (String key : storage.list(SiteFiles.keysOf(siteId))) {
                    removing.accept(key);
                    storage.deleteIfExists(key);
                }
                storage.deleteFolder(SiteFiles.prefixOf(siteId));
            } catch (RuntimeException kept) {
                return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_files_kept")
                    .withArg("storage", name).withArg("folder", SiteFiles.prefixOf(siteId))
                    .withArg("server", LinkedServers.ownName())
                    .withArg("reason", Objects.requireNonNullElse(kept.getMessage(), kept.getClass().getSimpleName()));
            }
        }
        return null;
    }

    /** @return the settings a landed address takes: its files in this server's own place, no earlier storage */
    static @NonNull Map<String, Object> landedSettings(@Nullable Object settings) {
        Map<String, Object> landed = new LinkedHashMap<>(RawValues.map(settings));
        landed.remove(StaticUpstreamKind.STORAGE.getName());
        landed.remove(SiteFiles.EARLIER_STORAGES);
        return landed;
    }

    /** @return the path under an address's files that an entry names; one that leaves them is refused */
    private static @NonNull String pathOf(@NonNull String entry, @NonNull String path) throws IOException {
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.contains("\\")) {
                throw new IOException("The archive names a file outside the address's files: " + entry);
            }
        }
        return path;
    }

    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, Object> map(byte @NonNull [] bytes) throws IOException {
        Object parsed = Zenit.DRY.parseJsonTree(new String(bytes, StandardCharsets.UTF_8));
        if (parsed instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IOException("The archive's facts are not readable");
    }

    private static @NonNull MessageDigest sha256() {
        return DigestAlgorithm.SHA_256.digest();
    }
}
