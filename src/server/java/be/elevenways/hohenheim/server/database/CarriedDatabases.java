package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MovedGrants;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The databases an app takes along when it moves to another server of the cluster: refused, measured, held and dumped
 * where it leaves, checked, made, loaded and verified where it lands before the app starts there, and kept with the
 * app's leftover in the trash where it left until its delete for good.
 *
 * AIDEV-NOTE: the refusals of a database that cannot leave are DatabaseServerMoves' own (requireLeavable,
 * requireOldEngineGone, sharedServerFor, requireDedicatedRoom, requireUnrecordedAbsent), never a copy: a move to
 * another host and a move to another server refuse a database in the same words, but for where a caller names one of
 * several shared database servers (the host move's form, this move's tool argument) and for a record name taken.
 *
 * AIDEV-NOTE: a move back lands over the leftover the move away left: the leftover's databases hold the very names
 * (the record name keys a dedicated engine's data volume, the logical name and user are one per shared server), and
 * no engine renames them aside (MongoDB and MySQL have no database rename, a Docker volume cannot be renamed). So each
 * is SET ASIDE inside the landing: dumped with its fingerprint into the landing's staging, then removed, which
 * releases its name to the arrival; a landing that fails lands it back from that dump for the leftover, compared by
 * fingerprint, as it was (its own engine stopped again when it was, no code); one that succeeds drops the dump with
 * the staging.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CarriedDatabases {

    /** The key of the plan and of the archive's moved part listing the databases. */
    public static final String DATABASES = "databases";

    /** The key of the plan and of the moved part naming the shared database server the caller chose there. */
    public static final String DATABASE_SERVER = "database_server";

    /** The key of the plan holding the databases' measured size in bytes. */
    public static final String DATABASE_BYTES = "database_bytes";

    /** The words of a refusal for several shared database servers of a kind there and none named: the tool names it. */
    private static final String SEVERAL_SERVERS = "move_server_database_server_choice";

    private CarriedDatabases() {
    }

    // -- where the app leaves --------------------------------------------------------------------------------

    /**
     * The databases the app takes along, each refused before anything stops as a move to another host refuses it,
     * then measured by its own engine.
     *
     * @throws Violations naming the first database that cannot move and why, or that its engine could not measure
     */
    public static @NonNull Outgoing outgoing(@NonNull Row app) {
        String appName = InstanceModel.nameOf(app);
        int owner = ApplicationReleases.linkOwnerOf(app);
        Map<Integer, String> prefixes = prefixesOf(owner);
        DatabaseService service = new DatabaseService();
        List<Leaving> leaving = new ArrayList<>();
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            String shown = DatabaseServerMoves.shownName(database);
            try {
                DatabaseServerMoves.requireLeavable(database, owner, appName);
                if (DatabaseModel.isShared(database)) {
                    DatabaseServerMoves.requireOldEngineGone(database, shown);
                }
            } catch (DatabaseServerMoves.Refused refused) {
                throw Violations.ofForm(refused.words);
            }
            long bytes;
            try {
                EngineHost host = EngineHost.serving(database);
                bytes = service.measure(host, service.handleOf(database, host), database.get(DatabaseModel.DB_NAME));
            } catch (IOException | RuntimeException unmeasured) {
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_database_unmeasured")
                    .withArg("database", shown).withArg("reason", HohenheimViolations.reasonOf(unmeasured)));
            }
            leaving.add(new Leaving(database, prefixes.get((Integer) database.get(DatabaseModel.ID)), bytes));
        }
        return new Outgoing(leaving);
    }

    /** One database leaving with its app: its record, its link's prefix and its size as its engine said it. */
    private record Leaving(@NonNull Row database, @Nullable String envPrefix, long bytes) {

        /** @return what the other server checks before it mints the ticket: no secret in it */
        @NonNull Map<String, Object> plan() {
            Map<String, Object> plan = wireOf(this.database, this.envPrefix);
            plan.put("bytes", this.bytes);
            return plan;
        }
    }

    /** @return a database as a move's plan and archive carry it, its code included and no secret in it */
    private static @NonNull Map<String, Object> wireOf(@NonNull Row database, @Nullable String envPrefix) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("code", RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID,
            String.valueOf((Object) database.get(DatabaseModel.ID))));
        wire.put("name", database.get(DatabaseModel.NAME));
        wire.put("engine", ManagedDatabase.engineOf(database).token());
        // The image it runs, a shared one its server's (EngineHost#serving): the landing keeps it on that image line.
        wire.put("image", EngineHost.serving(database).resolvedImage());
        // The extensions it was made with (null: stored before records stored them): never one more where it lands.
        wire.put("extensions", database.get(DatabaseModel.EXTENSIONS));
        wire.put("placement", DatabaseModel.isShared(database) ? DatabaseModel.PLACEMENT_SHARED
            : DatabaseModel.PLACEMENT_DEDICATED);
        wire.put("db_name", database.get(DatabaseModel.DB_NAME));
        wire.put("db_user", database.get(DatabaseModel.DB_USER));
        wire.put("ephemeral", Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL)));
        wire.put("memory_mb", database.get(DatabaseModel.MEMORY_LIMIT_MB));
        wire.put("cpus", database.get(DatabaseModel.CPU_LIMIT));
        wire.put("env_prefix", envPrefix);
        // Its backup target travels by its name, which the other server must hold (refused at its ticket if not).
        wire.put("backup_target", BackupTargetModel.nameOf(database.get(DatabaseModel.BACKUP_TARGET_ID)));
        return wire;
    }

    /** @return the link prefix of each database the app owning links {@code owner} uses, by database id */
    private static @NonNull Map<Integer, String> prefixesOf(int owner) {
        Map<Integer, String> prefixes = new LinkedHashMap<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(owner)) {
            prefixes.put(link.get(InstanceDatabaseModel.DATABASE_ID), link.get(InstanceDatabaseModel.ENV_PREFIX));
        }
        return prefixes;
    }

    /**
     * Dumps one database into {@code folder}, sealed under {@code keys}, with the content fingerprint it was dumped at,
     * putting that fingerprint, its password and the dump's file name into {@code carried}; the caller holds its
     * content lease.
     *
     * @return the sealed dump, which only {@link DumpSource#written} reads again
     */
    private static @NonNull Path dumpCarried(@NonNull DatabaseService service, @NonNull Row database,
                                             @NonNull Map<String, Object> carried, @NonNull Path folder,
                                             @NonNull String baseName, @NonNull BackupKeys keys) throws IOException {
        Files.createDirectories(folder);
        return service.underCredentialClaim(database, InstanceOperationLock.Contention.QUEUE, (current, host) -> {
            String handle = service.handleOf(current, host);
            carried.put("fingerprint", service.fingerprint(host, handle, current.get(DatabaseModel.DB_NAME)));
            carried.put("db_password", current.get(DatabaseModel.DB_PASSWORD));
            Path dump = service.dumpToFile(current, host, folder, baseName, ManagedDatabase.DumpBound.SETTING,
                DumpForm.sealed(keys));
            carried.put("file", dump.getFileName().toString());
            return dump;
        });
    }

    /** The databases an app takes along, from its check until it is out of service where it was. */
    public static final class Outgoing {

        private final @NonNull List<Leaving> leaving;

        private Outgoing(@NonNull List<Leaving> leaving) {
            this.leaving = List.copyOf(leaving);
        }

        /** @return whether the app takes no database along */
        public boolean isEmpty() {
            return this.leaving.isEmpty();
        }

        /** @return how many bytes its databases hold, as their engines said */
        public long bytes() {
            long total = 0;
            for (Leaving database : this.leaving) {
                total = Math.addExact(total, database.bytes());
            }
            return total;
        }

        /** @return the databases as the plan tells the other server of them, no secret among them */
        public @NonNull List<Map<String, Object>> plan() {
            List<Map<String, Object>> plan = new ArrayList<>();
            for (Leaving database : this.leaving) {
                plan.add(database.plan());
            }
            return plan;
        }

        /**
         * Runs the rest of the move holding the content lease of every database it takes along, refused at once
         * ({@code database_busy}) while a dump, restore or provisioning of one runs.
         */
        public <T> T holding(DatabaseServerMoves.@NonNull Held<T> work) throws IOException {
            List<Integer> ids = new ArrayList<>();
            for (Leaving database : this.leaving) {
                ids.add(database.database().get(DatabaseModel.ID));
            }
            return DatabaseServerMoves.holdingAll(ids, work);
        }

        /**
         * Dumps every database into {@code folder} once the app stopped, each sealed under the move's own keys with
         * the content fingerprint it was dumped at, under the leases {@link #holding} took.
         *
         * @param moved the archive's moved part, which takes the databases with their credentials and their files
         * @param keys  the keys the move's archive is written under, which the server it lands on holds too
         * @return the dumps by their archive entry name, to be put in the archive beside the app
         * @throws IOException naming the database whose dump failed
         */
        public @NonNull Map<String, Path> dump(@NonNull Path folder, @NonNull Map<String, Object> moved,
                                               @NonNull BackupKeys keys) throws IOException {
            DatabaseService service = new DatabaseService();
            Map<String, Path> files = new LinkedHashMap<>();
            List<Map<String, Object>> databases = new ArrayList<>();
            List<Map<String, Object>> payloads = new ArrayList<>();
            int index = 0;
            for (Leaving leaving : this.leaving) {
                Map<String, Object> carried = leaving.plan();
                Path dump = dumpCarried(service, leaving.database(), carried, folder, "database-" + index++, keys);
                BackupManifest.PayloadEntry payload = new BackupManifest.PayloadEntry(
                    dump.getFileName().toString(), BackupArchive.sha256Of(dump), Files.size(dump));
                files.put(BackupArchive.MOVED_PREFIX + payload.file(), dump);
                payloads.add(BackupManifest.movedPayload(payload));
                databases.add(carried);
            }
            moved.put(DATABASES, databases);
            moved.put(BackupManifest.MOVED_PAYLOADS, payloads);
            return files;
        }
    }

    /**
     * Leaves the app's databases with it as it is taken out of service here: each code given up (it names the copy on
     * the server the app moved to), each dedicated engine stopped, every record and link kept until the leftover's
     * delete for good; the app's trash takes the records into the trash with it (InstanceDatabaseLinks).
     *
     * @return the shown names of the databases it left, for the outcome
     */
    public static @NonNull List<String> leaveBehind(@NonNull Row app) {
        List<String> names = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (Row row : InstanceDatabaseLinks.databasesOf(app)) {
            names.add(DatabaseServerMoves.shownName(row));
            keys.add(String.valueOf((Object) row.get(DatabaseModel.ID)));
            if (!DatabaseModel.isShared(row)) {
                try {
                    DatabaseInstances.stop(EngineHost.dedicated(row));
                } catch (Exception unstopped) {
                    Blast.log("MOVE: the engine of", row.get(DatabaseModel.NAME), "the app left was not stopped -",
                        HohenheimViolations.reasonOf(unstopped));
                }
            }
        }
        if (!keys.isEmpty()) {
            MovedGrants.leaving(DatabaseModel.MODEL_ID, keys);
            DatabaseModel model = Models.get(DatabaseModel.class);
            DatabaseModel.CODE.forget(model, model.getResolvedDatasource(), keys);
        }
        return names;
    }

    // -- where the app lands ---------------------------------------------------------------------------------

    /**
     * Refuses databases this server cannot take, before the ticket is minted and so before anything stops where the app
     * is: a record name taken, a shared database server of the kind missing or not chosen, a logical name or user
     * taken there, no room for a dedicated engine.
     *
     * @param plan     the plan's {@link #DATABASES}
     * @param named    the shared database server the caller named, by its name or code here; null for none
     * @param leftover the app's leftover of an earlier move away from here, whose databases give way to these
     * @throws Violations naming the database and why
     */
    public static void requireReceivable(@NonNull List<Map<String, Object>> plan, int serverId,
                                         @Nullable String named, @Nullable Row leftover, @NonNull String appName) {
        if (plan.isEmpty()) {
            return;
        }
        String server = HostModel.nameOf(serverId);
        List<Row> givingWay = leftover == null ? List.of() : InstanceDatabaseLinks.databasesOf(leftover);
        DatabaseServerMoves moves = new DatabaseServerMoves(new DatabaseService());
        try {
            Row chosen = namedServer(named, serverId);
            if (chosen != null) {
                List<String> sharedKinds = new ArrayList<>();
                for (Map<String, Object> database : plan) {
                    if (DatabaseModel.PLACEMENT_SHARED.equals(database.get("placement"))) {
                        sharedKinds.add(String.valueOf(database.get("engine")));
                    }
                }
                DatabaseServerMoves.requireNamedFits(chosen, sharedKinds, appName);
            }
            for (Map<String, Object> database : plan) {
                Carried carried = Carried.of(database);
                Row taken = Models.get(DatabaseModel.class).nameHolder(carried.name());
                if (taken != null && !holds(givingWay, taken)) {
                    throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_database_name_taken")
                        .withArg("name", carried.name()).withArg("server", server));
                }
                if (!carried.shared()) {
                    DatabaseServerMoves.requireDedicatedRoom(carried.landing(serverId), carried.name(), server);
                    continue;
                }
                Row engine = DatabaseServerMoves.sharedServerFor(carried.engine(),
                    carried.engine().imageOf(carried.image()), serverId, chosen, carried.name(), false,
                    SEVERAL_SERVERS);
                int engineId = Objects.requireNonNull(engine).get(DatabaseEngineModel.ID);
                Row former = formerOn(givingWay, engineId, carried);
                try {
                    DatabaseService.requireLogicalFree(engineId, carried.databaseName(), carried.user(),
                        former == null ? null : former.get(DatabaseModel.ID));
                } catch (Violations takenThere) {
                    throw new DatabaseServerMoves.Refused(takenThere.all().get(0).message());
                }
                if (former == null) {
                    moves.requireUnrecordedAbsent(engine, carried.databaseName(), carried.user(), carried.name(),
                        server);
                }
            }
        } catch (DatabaseServerMoves.Refused refused) {
            throw Violations.ofForm(refused.words);
        }
    }

    /** @return the databases the plan names, as the plan's untyped list */
    @SuppressWarnings("unchecked")
    public static @NonNull List<Map<String, Object>> listed(@Nullable Object databases) {
        List<Map<String, Object>> listed = new ArrayList<>();
        if (databases instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    listed.add((Map<String, Object>) map);
                }
            }
        }
        return listed;
    }

    /** @return the bytes the plan says its databases hold */
    public static long bytesOf(@NonNull List<Map<String, Object>> plan) {
        long total = 0;
        for (Map<String, Object> database : plan) {
            if (database.get("bytes") instanceof Number bytes) {
                total = Math.addExact(total, Math.max(0L, bytes.longValue()));
            }
        }
        return total;
    }

    /**
     * @return the image each dedicated database of the plan runs its own engine from here, as its engine's create
     *         pulls it: what a move's target makes present before the app stops where it runs
     */
    public static @NonNull List<String> dedicatedImages(@NonNull List<Map<String, Object>> plan) {
        List<String> images = new ArrayList<>();
        for (Map<String, Object> database : plan) {
            Carried carried = Carried.of(database);
            if (!carried.shared()) {
                images.add(carried.engine().imageOf(carried.image()));
            }
        }
        return images;
    }

    /** Where a landing reads each database's dump, by the file name the moved part gives it. */
    @FunctionalInterface
    public interface Dumps {

        /** @return the dump, a file the landing deletes once it is loaded */
        @NonNull Path open(@NonNull String file) throws IOException;
    }

    /** @return the dumps a move's verified archive carries, each extracted into {@code work} as it is asked */
    public static @NonNull Dumps inArchive(BackupArchive.@NonNull Opened opened, @NonNull Path work) {
        Path folder = work.resolve("databases");
        return file -> BackupArchive.extractMoved(opened, file, folder.resolve(file));
    }

    /**
     * What one landing made and set aside here: the databases a take-back removes and the leftover's databases it
     * gives back.
     */
    public static final class Landing {

        private final List<Integer> made = new ArrayList<>();
        private final List<Aside> asides = new ArrayList<>();

        /** @return the ids of the databases this landing made, in the order it made them */
        public @NonNull List<Integer> made() {
            return List.copyOf(this.made);
        }
    }

    /**
     * One database of the leftover set aside for a landing: its record id, as the archive would carry it (no code),
     * the shared database server it was on, the server it was on, whether its own engine ran, the app owning its link
     * and its dump.
     */
    private record Aside(int id, @NonNull Map<String, Object> wire, @Nullable Integer engineId, int serverId,
                         boolean ran, int owner, @NonNull Path dump) {
    }

    /**
     * Lands the databases a move's part carries, for the app record {@code appId} made here and not started yet: the
     * leftover's databases set aside first, then each made (on the chosen shared database server, or as its own
     * engine), loaded, compared by content fingerprint and attached to the app, under the code and credentials it had.
     *
     * @param moved   the archive's moved part
     * @param keys    the keys the move's archive was written under: a dump of a server before sealed dumps is plain
     * @param aside   where the leftover's databases are dumped while set aside; the caller removes it after the landing
     * @param landing takes each database made, before anything of it can fail, and each set aside: what
     *                {@link #takeBack(Landing)} undoes
     * @throws IOException naming the database and the step that failed
     */
    public static void land(@NonNull Map<String, Object> moved, @NonNull Dumps dumps, @NonNull BackupKeys keys,
                            int appId, int serverId, @Nullable Row leftover, @NonNull Path aside,
                            @NonNull Landing landing) throws IOException {
        List<Map<String, Object>> databases = listed(moved.get(DATABASES));
        if (databases.isEmpty()) {
            return;
        }
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId), "the landed app");
        int owner = ApplicationReleases.linkOwnerOf(app);
        DatabaseService service = new DatabaseService();
        Row chosen;
        try {
            chosen = namedServer(moved.get(DATABASE_SERVER) instanceof String text ? text : null, serverId);
        } catch (DatabaseServerMoves.Refused refused) {
            throw Violations.ofForm(refused.words);
        }
        if (leftover != null) {
            int leftoverOwner = ApplicationReleases.linkOwnerOf(leftover);
            Map<Integer, String> prefixes = prefixesOf(leftoverOwner);
            int index = 0;
            for (Row former : InstanceDatabaseLinks.databasesOf(leftover)) {
                setAside(service, former, prefixes.get((Integer) former.get(DatabaseModel.ID)), leftoverOwner, aside,
                    "aside-" + index++, landing);
            }
        }
        for (Map<String, Object> database : databases) {
            Carried carried = Carried.of(database);
            Path dump = dumps.open(carried.file());
            try {
                DumpSource source = DumpSource.written(dump, keys);
                if (carried.shared()) {
                    landShared(service, carried, owner, serverId, chosen, source, landing.made);
                } else {
                    landDedicated(service, carried, owner, serverId, source, landing.made);
                }
            } finally {
                Files.deleteIfExists(dump);
            }
        }
    }

    /**
     * Sets one database of the leftover aside: its engine started when it is its own and stopped (the move away stops
     * it), dumped with its fingerprint under its content lease, then, once the landing holds the dump, removed with
     * its data and attachments, which releases its record name, logical name and user to the arrival; an engine it
     * started for a dump that failed is stopped again.
     *
     * AIDEV-NOTE: a kept engine never starts in the trash (DatabaseInstances.poweredInstance), so a dedicated database
     * of the leftover comes out of the trash with its engine first, claiming its room again or refused in words, and
     * goes back into it when its dump fails.
     */
    private static void setAside(@NonNull DatabaseService service, @NonNull Row former, @Nullable String envPrefix,
                                 int owner, @NonNull Path folder, @NonNull String baseName,
                                 @NonNull Landing landing) throws IOException {
        int id = former.get(DatabaseModel.ID);
        boolean ran = true;
        // Read before it leaves the trash, so nothing between its untrash and its guarded steps can fail.
        Map<String, Object> wire = wireOf(former, envPrefix);
        wire.remove("code");
        boolean outOfTrash = !DatabaseModel.isShared(former) && DatabaseModel.SOFT_DELETE.isTrashed(former);
        if (outOfTrash) {
            keep(id, false);
        }
        try {
            if (!DatabaseModel.isShared(former)) {
                EngineHost own = EngineHost.dedicated(former);
                ran = DatabaseInstances.liveStatus(own).running();
                try {
                    DatabaseInstances.start(own, DeployTrigger.SYSTEM);
                } catch (IOException | RuntimeException failed) {
                    throw failed;
                } catch (Exception failed) {
                    throw new IOException("The engine of database '" + former.get(DatabaseModel.NAME)
                        + "' the app left here did not start to be set aside: " + HohenheimViolations.reasonOf(failed),
                        failed);
                }
            }
        } catch (IOException | RuntimeException failed) {
            if (outOfTrash) {
                keep(id, true);
            }
            throw failed;
        }
        Path dump;
        try {
            dump = DatabaseContentLock.exclusive(id, InstanceOperationLock.Contention.QUEUE,
                () -> dumpCarried(service, former, wire, folder, baseName, ownKeys()));
        } catch (IOException | RuntimeException failed) {
            if (!ran) {
                stopOwn(former, String.valueOf((Object) former.get(DatabaseModel.NAME)));
            }
            if (outOfTrash) {
                keep(id, true);
            }
            throw failed;
        }
        // Held by the landing before anything of it goes: a removal that fails half-way is given back too.
        landing.asides.add(new Aside(id, wire, former.get(DatabaseModel.ENGINE_ID),
            HostModel.canonicalHostId(former.get(DatabaseModel.HOST_ID)), ran, owner, dump));
        removeForGood(id, true);
    }

    /** Stops a dedicated database's own engine, logged when it does not stop: the leftover keeps it as it can. */
    private static void stopOwn(@NonNull Row database, @NonNull String name) {
        try {
            DatabaseInstances.stop(EngineHost.dedicated(database));
        } catch (Exception unstopped) {
            Blast.log("MOVE: the engine of", name, "the app left here was not stopped again -",
                HohenheimViolations.reasonOf(unstopped));
        }
    }

    /**
     * Takes a database of the leftover into the trash or out of it, its own engine following it (DatabaseInstances), in
     * one transaction; as the landing's own write, whose gates already ran.
     */
    private static void keep(int id, boolean trashed) {
        DatabaseModel model = Models.get(DatabaseModel.class);
        model.getResolvedDatasource().withTransaction(transaction -> TenantWrites.inAuthorizedOperation(() -> {
            Row row = StoredRows.byId(model, id);
            if (row == null || trashed == DatabaseModel.SOFT_DELETE.isTrashed(row)) {
                return;
            }
            if (trashed) {
                DatabaseModel.SOFT_DELETE.trash(row);
            } else {
                DatabaseModel.SOFT_DELETE.restore(row);
            }
        }));
    }

    /**
     * Lands a database set aside back for the leftover it was taken from, compared by fingerprint: its record, link,
     * logical name, user and password as they were, its own engine stopped again when it was, no code and in the trash
     * with the leftover, as the move away left it; what a give-back that fails made is removed again.
     */
    private static void giveBack(@NonNull DatabaseService service, @NonNull Aside aside) throws IOException {
        Carried carried = Carried.of(aside.wire());
        Row kept = StoredRows.byId(Models.get(DatabaseModel.class), aside.id());
        if (kept != null) {
            // Its removal stopped half-way: the record and its data stand, only its attachment went.
            if (Models.get(InstanceDatabaseModel.class).find()
                    .where(InstanceDatabaseModel.DATABASE_ID.eq(aside.id())).first() == null) {
                Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
                link.set(InstanceDatabaseModel.INSTANCE_ID, aside.owner());
                link.set(InstanceDatabaseModel.DATABASE_ID, aside.id());
                link.set(InstanceDatabaseModel.ENV_PREFIX, carried.envPrefix());
                Models.get(InstanceDatabaseModel.class).save(link);
            }
            // Out of the trash to be set aside, it goes back there with the leftover, its engine stopped again.
            if (!DatabaseModel.SOFT_DELETE.isTrashed(kept)) {
                if (!carried.shared() && !aside.ran()) {
                    stopOwn(kept, carried.name());
                }
                keep(aside.id(), true);
            }
            return;
        }
        List<Integer> made = new ArrayList<>();
        try {
            DumpSource source = DumpSource.written(aside.dump(), ownKeys());
            if (carried.shared()) {
                Row engine = aside.engineId() == null ? null
                    : Models.get(DatabaseEngineModel.class).findById(aside.engineId());
                landShared(service, carried, aside.owner(), aside.serverId(), engine, source, made);
            } else {
                landDedicated(service, carried, aside.owner(), aside.serverId(), source, made);
            }
        } catch (IOException | RuntimeException failed) {
            takeBack(made);
            throw failed;
        }
        if (!carried.shared() && !aside.ran()) {
            stopOwn(Objects.requireNonNull(Models.get(DatabaseModel.class).findById(made.get(0))), carried.name());
        }
        List<String> keys = new ArrayList<>();
        for (Integer id : made) {
            keys.add(String.valueOf(id));
        }
        DatabaseModel model = Models.get(DatabaseModel.class);
        DatabaseModel.CODE.forget(model, model.getResolvedDatasource(), keys);
        // The leftover it comes back to is in the trash: the trash of its app took it along there, so it goes back too.
        for (Integer id : made) {
            keep(id, true);
        }
    }

    /** The keys a leftover's database is set aside under: this server's own, which no other server reads. */
    private static @NonNull BackupKeys ownKeys() {
        return BackupKeys.of(FieldEncryption.requireKeyring());
    }

    /** A logical database on the chosen shared database server: THE landing a move onto a shared server makes. */
    private static void landShared(@NonNull DatabaseService service, @NonNull Carried carried, int owner, int serverId,
                                   @Nullable Row chosen, @NonNull DumpSource source, @NonNull List<Integer> landed)
            throws IOException {
        Row engine;
        try {
            engine = DatabaseServerMoves.sharedServerFor(carried.engine(), carried.engine().imageOf(carried.image()),
                serverId, chosen, carried.name(), false, SEVERAL_SERVERS);
        } catch (DatabaseServerMoves.Refused refused) {
            throw Violations.ofForm(refused.words);
        }
        int engineId = Objects.requireNonNull(engine).get(DatabaseEngineModel.ID);
        DatabaseEngines.ensureRunning(engineId);
        EngineHost target = EngineHost.ofEngine(DatabaseEngines.require(engineId));
        Row shape = Models.get(DatabaseModel.class).createEmptyRow();
        shape.set(DatabaseModel.NAME, carried.name());
        shape.set(DatabaseModel.DB_NAME, carried.databaseName());
        shape.set(DatabaseModel.DB_USER, carried.user());
        shape.set(DatabaseModel.EXTENSIONS, carried.extensions());
        shape.set(DatabaseModel.DB_PASSWORD, carried.password());
        int[] made = {0};
        // The verified dump, read again as the load streams it.
        service.landLogical(shape, target, carried.user(), source, carried.fingerprint(), new DatabaseService.MadeFact() {
            @Override
            public void made() {
                made[0] = attachNew(service, carried, owner, serverId, target.image(), engineId);
                landed.add(made[0]);
            }

            @Override
            public void dropped() throws IOException {
                // The arriving app is not taken back yet: its attachment would keep the database from going.
                removeForGood(made[0], true);
                landed.remove((Integer) made[0]);
            }
        }, () -> {
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(made[0]))
                .assign(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE).updateAll();
            return null;
        });
    }

    /** Its own engine, of the same engine and image: made, served, loaded through the restore lane and compared. */
    private static void landDedicated(@NonNull DatabaseService service, @NonNull Carried carried, int owner,
                                      int serverId, @NonNull DumpSource source, @NonNull List<Integer> landed)
            throws IOException {
        int id = attachNew(service, carried, owner, serverId, carried.image(), null);
        landed.add(id);
        Row row = Objects.requireNonNull(Models.get(DatabaseModel.class).findById(id), "the landed database");
        service.provisionInserted(row);
        DatabaseContentLock.exclusive(id, InstanceOperationLock.Contention.QUEUE, () -> service.underCredentialClaim(
            Objects.requireNonNull(Models.get(DatabaseModel.class).findById(id)),
            InstanceOperationLock.Contention.QUEUE, (current, host) -> {
                service.loadInto(current, host, source);
                String after = service.fingerprint(host, service.handleOf(current, host), carried.databaseName());
                if (!carried.fingerprint().equals(after)) {
                    throw new IOException("Content fingerprint of database '" + carried.name() + "' differs after"
                        + " the load here (before: " + carried.fingerprint() + "; after: " + after + ")");
                }
                return null;
            }));
    }

    /**
     * Makes the record of a carried database here and attaches it to the app, in one transaction, under the code it
     * had where it comes from.
     *
     * @return the record's id
     */
    private static int attachNew(@NonNull DatabaseService service, @NonNull Carried carried, int owner, int serverId,
                                 @Nullable String image, @Nullable Integer engineId) {
        DatabaseModel model = Models.get(DatabaseModel.class);
        int[] id = {0};
        model.getResolvedDatasource().withTransaction(transaction -> {
            Row row = service.insertCarried(carried.name(), carried.engine(), image, carried.user(),
                carried.password(), carried.databaseName(), carried.ephemeral(), HostModel.nameOf(serverId),
                carried.limits(), carried.shared() ? DatabaseModel.PLACEMENT_SHARED
                    : DatabaseModel.PLACEMENT_DEDICATED, engineId, carried.extensions());
            id[0] = row.get(DatabaseModel.ID);
            if (carried.code() != null) {
                DatabaseModel.CODE.adopt(model, String.valueOf(id[0]), carried.code());
            }
            Object target = carried.wire().get("backup_target");
            if (target != null) {
                Integer targetId = BackupTargetModel.idNamed(target);
                if (targetId == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_backup_target_missing")
                        .withArg("name", carried.name()).withArg("target", String.valueOf(target))
                        .withArg("server", LinkedServers.ownName()));
                }
                model.find().where(DatabaseModel.ID.eq(id[0])).assign(DatabaseModel.BACKUP_TARGET_ID, targetId)
                    .updateAll();
            }
            InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
            Row link = links.createEmptyRow();
            link.set(InstanceDatabaseModel.INSTANCE_ID, owner);
            link.set(InstanceDatabaseModel.DATABASE_ID, id[0]);
            link.set(InstanceDatabaseModel.ENV_PREFIX, carried.envPrefix());
            links.save(link);
        });
        return id[0];
    }

    /** @return the ids of the databases attached to an app that is still arriving, read before it is taken back */
    public static @NonNull List<Integer> arrivedWith(int appId) {
        Row app = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(appId)).first();
        return app == null ? List.of() : InstanceDatabaseLinks.databasesOf(app).stream()
            .map(database -> database.get(DatabaseModel.ID)).toList();
    }

    /**
     * Takes back what a failed landing did here: each database it made removed for good with its data, then each
     * database of the leftover it set aside given back; one that would not go or come back is logged and left as it
     * stands, never thrown over the landing's own failure.
     */
    public static void takeBack(@NonNull Landing landing) {
        takeBack(landing.made);
        landing.made.clear();
        DatabaseService service = new DatabaseService();
        for (Aside aside : landing.asides) {
            try {
                giveBack(service, aside);
            } catch (IOException | RuntimeException kept) {
                Blast.log("MOVE: a database of the leftover the failed landing set aside was not given back -",
                    aside.wire().get("name"), HohenheimViolations.reasonOf(kept));
            }
        }
        landing.asides.clear();
    }

    /**
     * Takes back the databases a landing made here: each removed for good with its data; one that would not go is
     * logged and left for its own delete, never thrown over the landing's own failure.
     */
    public static void takeBack(@NonNull List<Integer> ids) {
        for (Integer id : List.copyOf(ids)) {
            try {
                removeForGood(id, false);
            } catch (IOException | RuntimeException kept) {
                Blast.log("MOVE: a database the failed landing made stays -", id,
                    HohenheimViolations.reasonOf(kept));
            }
        }
    }

    /**
     * Removes for good, with their data, the databases a move away left with the app in the trash: what its delete for
     * good does first.
     *
     * @return the shown names of the databases removed
     * @throws IOException naming the database that would not go
     */
    public static @NonNull List<String> purgeLeftBehind(@NonNull Row app) throws IOException {
        List<String> names = new ArrayList<>();
        if (app.get(InstanceModel.MOVE_TO) == null) {
            return names;
        }
        for (Row database : InstanceDatabaseLinks.databasesOf(app)) {
            removeForGood(database.get(DatabaseModel.ID), false);
            names.add(DatabaseServerMoves.shownName(database));
        }
        return names;
    }

    /**
     * Removes one database for good with its data, then gives up its code, which a move carries and lands here or
     * elsewhere again; a database that would not go keeps its code and attachments, so its app still names it.
     *
     * @param detach whether to drop its attachments first: the app it is attached to still runs (a landing that
     *               gives it up before the app is taken back); a trashed app's attachments go with it anyway
     */
    private static void removeForGood(int id, boolean detach) throws IOException {
        if (detach) {
            Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.DATABASE_ID.eq(id)).delete();
        }
        new DatabaseService().destroyById(id, true);
        DatabaseModel model = Models.get(DatabaseModel.class);
        DatabaseModel.CODE.forget(model, model.getResolvedDatasource(), List.of(String.valueOf(id)));
    }

    /** @return whether the record is one of these */
    private static boolean holds(@NonNull List<Row> rows, @NonNull Row row) {
        Set<Object> ids = new LinkedHashSet<>();
        for (Row held : rows) {
            ids.add(held.get(DatabaseModel.ID));
        }
        return ids.contains(row.get(DatabaseModel.ID));
    }

    /** @return the leftover's record on that shared database server holding the carried logical name, null for none */
    private static @Nullable Row formerOn(@NonNull List<Row> givingWay, int engineId, @NonNull Carried carried) {
        for (Row former : givingWay) {
            if (Objects.equals(former.get(DatabaseModel.ENGINE_ID), engineId)
                    && carried.databaseName().equals(former.get(DatabaseModel.DB_NAME))) {
                return former;
            }
        }
        return null;
    }

    /**
     * @return the shared database server the caller named here, by its code or name; null when none was named
     * @throws DatabaseServerMoves.Refused for a name no shared database server of this server answers to
     */
    private static @Nullable Row namedServer(@Nullable String named, int serverId) throws DatabaseServerMoves.Refused {
        if (named == null || named.isBlank()) {
            return null;
        }
        String text = named.trim();
        DatabaseEngineModel engines = Models.get(DatabaseEngineModel.class);
        String key = RecordCodes.keyOfCode(DatabaseEngineModel.MODEL_ID, text);
        Row engine = key == null ? null : engines.find().where(DatabaseEngineModel.ID.eq(Integer.valueOf(key))).first();
        if (engine == null) {
            engine = engines.find().where(DatabaseEngineModel.NAME.eq(text))
                .orderBy(DatabaseEngineModel.ID, SortOrder.ASC).first();
        }
        if (engine == null || HostModel.canonicalHostId(engine.get(DatabaseEngineModel.HOST_ID)) != serverId) {
            throw new DatabaseServerMoves.Refused(HohenheimMicrocopy.VIOLATIONS.of(
                "migrate_database_server_elsewhere")
                .withArg("engine", text).withArg("server", HostModel.nameOf(serverId)));
        }
        return engine;
    }

    /** One database as the plan and the archive's moved part carry it. */
    private record Carried(@NonNull Map<String, Object> wire) {

        static @NonNull Carried of(@NonNull Map<String, Object> wire) {
            if (!(wire.get("name") instanceof String) || !(wire.get("db_name") instanceof String)
                    || !(wire.get("db_user") instanceof String)
                    || ManagedDatabase.Engine.forToken(String.valueOf(wire.get("engine"))) == null) {
                throw new IllegalArgumentException("A carried database is not named with its engine and logical names");
            }
            return new Carried(wire);
        }

        @NonNull String name() {
            return (String) this.wire.get("name");
        }

        @Nullable String code() {
            return this.wire.get("code") instanceof String code && !code.isBlank() ? code : null;
        }

        ManagedDatabase.@NonNull Engine engine() {
            return Objects.requireNonNull(ManagedDatabase.Engine.forToken(String.valueOf(this.wire.get("engine"))));
        }

        @Nullable String image() {
            return this.wire.get("image") instanceof String image && !image.isBlank() ? image : null;
        }

        /** @return the extensions it was made with as stored where it comes from, null as stored before they were */
        @Nullable String extensions() {
            return this.wire.get("extensions") instanceof String extensions ? extensions : null;
        }

        boolean shared() {
            return DatabaseModel.PLACEMENT_SHARED.equals(this.wire.get("placement"));
        }

        @NonNull String databaseName() {
            return (String) this.wire.get("db_name");
        }

        @NonNull String user() {
            return (String) this.wire.get("db_user");
        }

        @NonNull String password() {
            return Objects.toString(this.wire.get("db_password"), "");
        }

        boolean ephemeral() {
            return Boolean.TRUE.equals(this.wire.get("ephemeral"));
        }

        @NonNull ResourceLimits limits() {
            return ResourceLimits.of(this.wire.get("memory_mb") instanceof Number memory ? memory.intValue() : null,
                this.wire.get("cpus") instanceof Number cpus ? cpus.doubleValue() : null);
        }

        @Nullable String envPrefix() {
            return this.wire.get("env_prefix") instanceof String prefix ? prefix : null;
        }

        @NonNull String fingerprint() {
            return Objects.toString(this.wire.get("fingerprint"), "");
        }

        @NonNull String file() {
            Object file = this.wire.get("file");
            if (!(file instanceof String text) || text.isBlank() || text.contains("/") || text.contains("..")) {
                throw new IllegalArgumentException("A carried database names no dump file");
            }
            return text;
        }

        /** @return its own engine as it would stand on that server, for the room check */
        @NonNull EngineHost landing(int serverId) {
            return new EngineHost(DatabaseModel.MODEL_ID, 0, name(), engine(), image(), ephemeral(), "", "", "",
                serverId, limits(), false);
        }
    }
}
