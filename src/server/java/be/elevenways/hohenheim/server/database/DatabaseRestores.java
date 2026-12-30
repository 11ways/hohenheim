package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.Secrets;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.InstanceQuota;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.mcp.ToolArgumentWord;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.DurableFiles;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * Restores a dump into a managed database: a STORED dump ({@link DatabaseDumpModel}) into a new database of the
 * dump's kind and image, or in place into the database it was taken from; an OUTSIDE dump (the Restore tab's upload,
 * or a file of an app's or a site's tree) in place into the database it names. Every in-place restore takes a fresh
 * dump of the database first.
 *
 * AIDEV-NOTE: there is ONE in-place restore ({@link #replace}): the Backups tab's and the Restore tab's upload both
 * fetch, verify and scan the dump first, then take the database's {@link DatabaseContentLock}, the pre-restore dump
 * and the load under it, so no dump or restore runs between those two and a long first pass holds no backup of the
 * database off. A dump carries --clean (ManagedDatabase.Engine.dumpCommand),
 * so loading one replaces same-named objects; the pre-restore dump is what makes that recoverable. A failed load is
 * refused in words that say whether the database is as it was (an engine that restores atomically) or may be mixed,
 * then naming the pre-restore dump to recover from.
 *
 * AIDEV-NOTE: every restore REFUSES while another dump or restore of the database runs ({@code database_busy}),
 * never queueing: the upload runs on a request thread and the stored dump's restores in a run. What a restore refuses
 * before its pre-restore dump costs nothing: an ephemeral database whose engine restores by restart, and a dump that
 * creates or connects to a database of its own (ManagedDatabase.Engine.databaseSwitchIn), which a load into one
 * database cannot honour.
 *
 * AIDEV-NOTE: there is no second restore implementation here. A stored dump's artifact is fetched and verified whole
 * ({@link DatabaseBackups#openVerified}) BEFORE anything is created or overwritten, and every load goes through
 * {@link DatabaseService#restoreFromFile}, which refuses a tenant-originated call: restores are operator acts. The
 * verified artifact is decrypted again as the load reads it ({@link DumpSource.Sealed}): no plaintext of a stored dump
 * is ever staged. A restore into a new database lands where {@link #landingsOf} says, on the dump's image's line, so
 * the same engine version serves it. Its cleanup acts on the record id its own
 * insert created, never on the name: a name another record holds is refused by that insert, and a refused insert
 * removes nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseRestores {

    /** How much of the offending statement a whole-server refusal quotes. */
    private static final int QUOTED_STATEMENT = 120;

    private DatabaseRestores() {
    }

    /**
     * What a restore left: the new database's record for a restore into a new one, the pre-restore dump's row for a
     * restore in place.
     *
     * @param clientSaid only the recognised document tally, never raw client output
     */
    public record Restored(@NonNull Row record, @NonNull String clientSaid) {
        public Restored {
            clientSaid = ManagedDatabase.restoreTally(clientSaid);
        }

        /** @return the completion message and a document tally when available */
        public @NonNull Microcopy line(@NonNull Microcopy done) {
            return completion(done, this.clientSaid);
        }
    }

    /** The only client text a completion may carry, including one read from a previous release. */
    public static @NonNull Microcopy completion(@NonNull Microcopy done, @NonNull String output) {
        String tally = ManagedDatabase.restoreTally(output);
        return tally.isEmpty() ? done : HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_client_said")
            .withArg("done", done).withArg("said", tally);
    }

    /**
     * Where a restore of a dump into a new database lands, said before anything is made.
     *
     * @param placement {@link DatabaseModel#PLACEMENT_SHARED} or {@link DatabaseModel#PLACEMENT_DEDICATED}
     * @param engine    the database server it lands on; null for a container of its own, or for a server of its
     *                  line the insert makes on the host as none runs there ({@link DatabaseEngines#findOrCreateShared})
     * @param serverId  the host it lands on: the source's, this one once the source is gone
     * @param words     where it lands, and why where that is not as the database the dump was taken from lives
     */
    public record Landing(@NonNull String placement, @Nullable Row engine, int serverId, @NonNull Microcopy words) {
    }

    /** {@link #restoreToNew(DatabaseService, int, String, Landing)} where {@link #landingsOf} puts it asked nothing. */
    public static @NonNull Restored restoreToNew(@NonNull DatabaseService service, int dumpId,
                                                 @NonNull String newName) {
        return restoreToNew(service, dumpId, newName, landingOf(requireDump(dumpId), null), null);
    }

    /** {@link #restoreToNew(DatabaseService, int, String, Landing, Integer)} with its engine's own memory. */
    public static @NonNull Restored restoreToNew(@NonNull DatabaseService service, int dumpId,
                                                 @NonNull String newName, @NonNull Landing landing) {
        return restoreToNew(service, dumpId, newName, landing, null);
    }

    /**
     * Creates a new database {@code newName} of the dump's engine and image where {@code landing} says (a logical
     * database on a database server, named and signed in as its own name says, or a container of its own with the
     * source's names), and loads the dump into it; a failed provision or load destroys the record this call created.
     *
     * @return the new database's record, with what the engine's client said
     * @throws Violations    {@code database_name_taken} when a record holds the name,
     *                       {@code database_logical_name_taken} or {@code database_logical_user_taken} when the
     *                       server holds its names; nothing is created or removed
     * @throws DomainRefusal {@code database_dump_unusable} when the dump is not complete, missing or tampered with;
     *                       {@code database_dump_whole_server} for a dump of more than one database;
     *                       {@code database_restore_memory_short} when the server it lands on has too little memory
     *                       for it, before anything is made; {@code database_restore_failed} when the failed restore's
     *                       database could not be removed
     * @param memoryMb       the memory the new database may use, as database_set takes it; null for its engine's own
     */
    public static @NonNull Restored restoreToNew(@NonNull DatabaseService service, int dumpId,
                                                 @NonNull String newName, @NonNull Landing landing,
                                                 @Nullable Integer memoryMb) {
        DatabaseModel.requireValidName(DatabaseModel.NAME.getName(), newName);
        Row dump = requireDump(dumpId);
        ManagedDatabase.Engine engine = engineOf(dump);
        Row source = sourceOf(dump);
        boolean shared = DatabaseModel.PLACEMENT_SHARED.equals(landing.placement());
        Path work = null;
        try {
            work = workDirectory(dumpId);
            DumpSource plain = fetch(dump, work);
            requireOneDatabase(engine, newName, plain);
            if (landing.engine() != null) {
                requireMemoryFor(EngineHost.ofEngine(landing.engine()), newName, engine, plain);
            }
            // A logical database is named and signed in as a new one on a server is (TenantDatabases): the source's
            // names are its own on that server. A container of its own keeps the source's.
            String user = shared ? TenantDatabases.userNameFor(newName)
                : source != null ? source.get(DatabaseModel.DB_USER) : null;
            String database = shared ? TenantDatabases.logicalNameFor(newName) : dump.get(DatabaseDumpModel.DB_NAME);
            // The insert refuses a taken name before any record exists; from here on the record is this call's own. A
            // dump naming no image was taken before dumps stored one: of a database running the unnamed image.
            Row inserted = service.insertRecord(newName, engine, engine.imageOf(dump.get(DatabaseDumpModel.IMAGE)),
                user == null || user.isBlank() ? "appuser" : user, Secrets.generatePassword(),
                database == null || database.isBlank() ? "app" : database, false, HostModel.nameOf(landing.serverId()),
                memoryMb == null ? ResourceLimits.none() : ResourceLimits.fromSettings(
                    Map.of(InstanceKindFields.MEMORY_LIMIT_MB, memoryMb)),
                DatabaseModel.STATUS_PROVISIONING, landing.placement(),
                landing.engine() == null ? null : landing.engine().get(DatabaseEngineModel.ID));
            int createdId = inserted.get(DatabaseModel.ID);
            try {
                service.provisionInserted(inserted);
                Row created = Objects.requireNonNull(Models.get(DatabaseModel.class).findById(createdId),
                    "the database the restore created");
                // Under the new database's own content lock: no dump of it may capture the half-loaded state.
                String said = DatabaseContentLock.exclusive(createdId, InstanceOperationLock.Contention.REFUSE,
                    () -> load(service, dump, created, plain));
                Blast.log("RESTORE: dump", dumpId, "restored into new", landing.placement(), "database", newName);
                return new Restored(created, said);
            } catch (IOException | RuntimeException failed) {
                removeHalfRestored(service, createdId, newName, failed);
                if (failed instanceof DomainRefusal || failed instanceof Violations) throw (RuntimeException) failed;
                throw new DomainRefusal(HohenheimRefusalReason.DATABASE_RESTORE_FAILED,
                    "restore into new database failed", loadProblem(failed)).asFinalReport();
            }
        } catch (IOException failed) {
            throw preparationFailed(failed);
        } finally {
            FileTrees.deleteQuietly(work);
        }
    }

    /**
     * @param chosen the caller's placement, null for none
     * @return where a restore of this dump into a new database lands ({@link #landingsOf})
     * @throws DomainRefusal {@code database_dump_unusable} for a dump of an engine this build does not know
     * @throws Violations    {@code database_placement_unknown}, {@code database_placement_unsupported}
     */
    public static @NonNull Landing landingOf(@NonNull Row dump, @Nullable String chosen) {
        engineOf(dump);
        return Objects.requireNonNull(landingsOf(List.of(dump), chosen).getFirst(), "a dump of a known engine lands");
    }

    /**
     * {@link #landingOf(Row, String)}, or on the database server named, as database_set takes it.
     *
     * @param databaseServer the database server named, null for where it lands
     * @throws Violations {@code dump_server_with_own} beside a placement of its own, {@code
     *                    database_placement_unsupported} for an engine without databases on a server, {@code
     *                    dump_server_cannot_hold} for a server of another engine or line, gone or not serving
     */
    public static @NonNull Landing landingOf(@NonNull Row dump, @Nullable String chosen,
                                             @Nullable Integer databaseServer) {
        if (databaseServer == null) {
            return landingOf(dump, chosen);
        }
        requirePlacement(chosen);
        ManagedDatabase.Engine engine = engineOf(dump);
        String argument = ToolArgumentWord.DATABASE_SERVER.word();
        if (DatabaseModel.PLACEMENT_DEDICATED.equals(chosen)) {
            throw Violations.ofField(argument, databaseServer,
                HohenheimMicrocopy.VIOLATIONS.of("dump_server_with_own"));
        }
        if (!engine.supportsLogicalDatabases()) {
            throw Violations.ofField(argument, databaseServer,
                HohenheimMicrocopy.VIOLATIONS.of("database_placement_unsupported").withArg("engine", engine.token()));
        }
        Row server = Models.get(DatabaseEngineModel.class).findById(databaseServer);
        String name = server == null ? "#" + databaseServer : String.valueOf((Object) server.get(DatabaseEngineModel.NAME));
        Microcopy refusal = server != null && !engine.token().equals(server.get(DatabaseEngineModel.ENGINE))
            ? lands("dump_holds_other_engine").withArg("engine", String.valueOf((Object) server.get(
                DatabaseEngineModel.ENGINE)))
            : holdRefusal(server, server != null && DatabaseEngines.keepingTheirData(List.of(server)).isEmpty(), engine,
                engine.imageOf(dump.get(DatabaseDumpModel.IMAGE)));
        if (refusal != null) {
            throw Violations.ofField(argument, databaseServer, HohenheimMicrocopy.VIOLATIONS.of(
                "dump_server_cannot_hold").withArg("engine", name).withArg("why", refusal));
        }
        return new Landing(DatabaseModel.PLACEMENT_SHARED, server, HostModel.canonicalHostId(
            Objects.requireNonNull(server).get(DatabaseEngineModel.HOST_ID)), lands("dump_lands_server_named")
            .withArg("engine", name));
    }

    /**
     * Where a restore of each of these dumps into a new database lands, on the host of the database it was taken from
     * (this one once that is gone): asked nothing, as that database lives, on its database server when that one can
     * hold it (it serves and runs the dump's line), else in a container of its own, saying why; asked shared, on that
     * server when it can hold it, else on the host's general server of the dump's line (made when none runs); asked
     * dedicated, in a container of its own.
     *
     * AIDEV-NOTE: until 2026-12-17 every restore into a new database was dedicated, unasked and unsaid: Ampcove's
     * database on its PostgreSQL server came back as a database container of its own on the fast area. One read of
     * the sources and one of their servers however many dumps are asked about (a list's availability asks this).
     *
     * @param chosen the caller's placement, null for none
     * @return per dump in order, its landing; null for a dump of an engine this build does not know (its run refuses)
     * @throws Violations {@code database_placement_unknown}, {@code database_placement_unsupported}
     */
    public static @NonNull List<@Nullable Landing> landingsOf(@NonNull List<? extends Row> dumps,
                                                             @Nullable String chosen) {
        requirePlacement(chosen);
        Set<Integer> sourceIds = new HashSet<>();
        for (Row dump : dumps) {
            Integer databaseId = dump.get(DatabaseDumpModel.DATABASE_ID);
            if (databaseId != null) sourceIds.add(databaseId);
        }
        Map<Integer, Row> sources = new HashMap<>();
        Set<Integer> serverIds = new HashSet<>();
        if (!sourceIds.isEmpty()) {
            for (Row source : Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.in(sourceIds)).all()) {
                sources.put(source.get(DatabaseModel.ID), source);
            }
        }
        // The database server each dump's database lived on: as it lives now, else as its dump remembers it.
        List<@Nullable Integer> livedOn = new ArrayList<>();
        for (Row dump : dumps) {
            Row source = sources.get((Integer) dump.get(DatabaseDumpModel.DATABASE_ID));
            Integer engineId = source == null ? dump.get(DatabaseDumpModel.DATABASE_SERVER_ID)
                : DatabaseModel.isShared(source) ? source.get(DatabaseModel.ENGINE_ID) : null;
            livedOn.add(engineId);
            if (engineId != null) serverIds.add(engineId);
        }
        Map<Integer, Row> servers = new HashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(DatabaseEngineModel.class).find()
                    .where(DatabaseEngineModel.ID.in(serverIds)).all()) {
                servers.put(server.get(DatabaseEngineModel.ID), server);
            }
        }
        List<@Nullable Integer> storedHosts = new ArrayList<>();
        for (int at = 0; at < dumps.size(); at++) {
            Row source = sources.get((Integer) dumps.get(at).get(DatabaseDumpModel.DATABASE_ID));
            Row server = livedOn.get(at) == null ? null : servers.get(livedOn.get(at));
            // A database gone lands where the server it lived on stands, when that still does.
            storedHosts.add(source != null ? source.get(DatabaseModel.HOST_ID)
                : server == null ? null : server.get(DatabaseEngineModel.HOST_ID));
        }
        Map<@Nullable Integer, Integer> hosts = HostModel.canonicalHostIds(storedHosts);
        Map<Integer, String> hostNames = new HashMap<>();
        Set<Integer> lost = servers.isEmpty() ? Set.of() : RestoreWaits.ownersThatLost(DatabaseEngineModel.MODEL_ID);
        Function<Row, String> names = TenantDatabases.shownNamesOf(List.copyOf(sources.values()));
        List<@Nullable Landing> landings = new ArrayList<>();
        for (int at = 0; at < dumps.size(); at++) {
            Row dump = dumps.get(at);
            ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(dump.get(DatabaseDumpModel.ENGINE));
            if (engine == null) {
                landings.add(null);
                continue;
            }
            Row source = sources.get((Integer) dump.get(DatabaseDumpModel.DATABASE_ID));
            int serverId = hosts.get(storedHosts.get(at));
            String host = hostNames.computeIfAbsent(serverId, HostModel::nameOf);
            Integer engineId = livedOn.get(at);
            landings.add(landing(dump, engine, source, source == null ? null : names.apply(source), engineId,
                engineId == null ? null : servers.get(engineId), engineId != null && lost.contains(engineId), serverId,
                host, chosen));
        }
        return landings;
    }

    /**
     * @throws Violations {@code database_placement_unknown} for a placement other than shared or dedicated; none
     *                    (null) is where it lands asked nothing
     */
    public static void requirePlacement(@Nullable String placement) {
        if (placement != null && !DatabaseModel.PLACEMENT_SHARED.equals(placement)
                && !DatabaseModel.PLACEMENT_DEDICATED.equals(placement)) {
            throw Violations.ofField(DatabaseModel.PLACEMENT.getName(), placement,
                HohenheimMicrocopy.VIOLATIONS.of("database_placement_unknown").withArg("placement", placement));
        }
    }

    /**
     * @return one dump's landing ({@link #landingsOf}), its source, that one's name and server read by the caller
     * @param livedOn the database server its database lived on, null for a container of its own or unknown
     * @param lost    whether that server's data went with its disk
     */
    private static @NonNull Landing landing(@NonNull Row dump, ManagedDatabase.@NonNull Engine engine,
                                            @Nullable Row source, @Nullable String sourceName,
                                            @Nullable Integer livedOn, @Nullable Row server, boolean lost, int serverId,
                                            @NonNull String host, @Nullable String chosen) {
        String image = engine.imageOf(dump.get(DatabaseDumpModel.IMAGE));
        boolean fromShared = livedOn != null;
        if (DatabaseModel.PLACEMENT_DEDICATED.equals(chosen) || chosen == null && !fromShared) {
            Microcopy words = chosen != null ? lands("dump_lands_own_chosen")
                : source == null ? lands("dump_lands_own_source_gone")
                : lands("dump_lands_own_as_source").withArg("source", sourceName);
            return new Landing(DatabaseModel.PLACEMENT_DEDICATED, null, serverId, words.withArg("server", host));
        }
        if (DatabaseModel.PLACEMENT_SHARED.equals(chosen) && !engine.supportsLogicalDatabases()) {
            throw Violations.ofField(DatabaseModel.PLACEMENT.getName(), chosen,
                HohenheimMicrocopy.VIOLATIONS.of("database_placement_unsupported").withArg("engine", engine.token()));
        }
        Microcopy refusal = fromShared ? holdRefusal(server, lost, engine, image) : null;
        String serverName = !fromShared ? "" : server == null ? "#" + livedOn
            : String.valueOf((Object) server.get(DatabaseEngineModel.NAME));
        if (fromShared && refusal == null) {
            return new Landing(DatabaseModel.PLACEMENT_SHARED, server, serverId, source == null
                ? lands("dump_lands_beside_gone").withArg("engine", serverName)
                : lands("dump_lands_beside").withArg("engine", serverName).withArg("source", sourceName));
        }
        // A server that lost its data with its disk is replaced as it was, one server for its databases: a container of
        // its own for each would ask the memory of as many servers.
        boolean replaced = chosen == null && server != null && lost;
        if (chosen == null && !replaced) {
            return new Landing(DatabaseModel.PLACEMENT_DEDICATED, null, serverId, lands("dump_lands_own_because")
                .withArg("server", host).withArg("engine", serverName).withArg("why", Objects.requireNonNull(refusal)));
        }
        Row general = DatabaseEngines.sharedFor(serverId, engine, image);
        Microcopy words = general != null ? lands(replaced ? "dump_lands_server_other" : "dump_lands_server_chosen")
            .withArg("engine", String.valueOf((Object) general.get(DatabaseEngineModel.NAME)))
            : lands(replaced ? "dump_lands_server_made" : "dump_lands_server_new").withArg("server", host);
        return new Landing(DatabaseModel.PLACEMENT_SHARED, general, serverId, refusal == null ? words
            : lands("dump_lands_instead").withArg("lands", words).withArg("engine", serverName)
                .withArg("why", refusal));
    }

    /**
     * @param lost whether the server's data went with its disk
     * @return why the database server a dump's source lives on cannot hold its restore into a new database: gone, its
     *         data gone with its disk, not serving, or running another line than the dump's; null when it can
     */
    private static @Nullable Microcopy holdRefusal(@Nullable Row server, boolean lost,
                                                   ManagedDatabase.@NonNull Engine engine,
                                                   @NonNull String image) {
        if (server == null) {
            return lands("dump_holds_gone");
        }
        if (lost) {
            return lands("dump_holds_lost");
        }
        if (!DatabaseModel.STATUS_ACTIVE.equals(server.get(DatabaseEngineModel.STATUS))) {
            return lands("dump_holds_not_serving");
        }
        String running = DatabaseEngines.runningImage(server);
        return engine.lineOf(running).equals(engine.lineOf(image)) ? null
            : lands("dump_holds_other_line").withArg("running", running).withArg("image", image);
    }

    private static @NonNull Microcopy lands(@NonNull String key) {
        return HohenheimMicrocopy.DATABASE_DUMP.of(key);
    }

    /**
     * Why each of these dumps cannot be restored into a new database now, in dump order (null where it can): one that
     * lands on a database server that runs books nothing; one that lands in a container of its own, or on a server
     * its insert makes, is judged on its host for a new engine of the dump's engine and image by the create pick's
     * own verdict ({@link InstancePlacement#createRefusalOn}), so a host without room refuses the call in the words
     * its booking would.
     *
     * AIDEV-NOTE: the dump's read says this of where it lands asked nothing; the restore's preflight asks
     * {@link #newDatabaseRefusal} of where its call puts it (LE9: an availability judging the unasked landing refused a
     * call naming a database server with room). The run's booking stays the arbiter of a host that filled since. One
     * verdict per host, engine and image however many dumps a list asks about. A dump of an unknown engine is not
     * judged here: its run refuses it.
     */
    public static @NonNull List<@Nullable Microcopy> newDatabaseRefusals(@NonNull List<? extends Row> dumps) {
        return refusals(dumps, landingsOf(dumps, null), null);
    }

    /** @return why the dump cannot be restored into a new database where {@code landing} puts it, null when it can */
    public static @Nullable Microcopy newDatabaseRefusal(@NonNull Row dump, @NonNull Landing landing,
                                                         @Nullable Integer memoryMb) {
        return refusals(List.of(dump), List.of(landing), memoryMb).getFirst();
    }

    private static @NonNull List<@Nullable Microcopy> refusals(@NonNull List<? extends Row> dumps,
                                                              @NonNull List<@Nullable Landing> landings,
                                                              @Nullable Integer memoryMb) {
        InstanceKindHandler kind = Objects.requireNonNull(
            InstanceKinds.getHandler(DatabaseContainerKind.ID.toString()), "the database container kind");
        String bucket = InstanceQuota.creationBucket();
        ResourceLimits limits = memoryMb == null ? ResourceLimits.none()
            : ResourceLimits.fromSettings(Map.of(InstanceKindFields.MEMORY_LIMIT_MB, memoryMb));
        Map<NewEngine, Optional<Microcopy>> verdicts = new HashMap<>();
        List<@Nullable Microcopy> refusals = new ArrayList<>();
        for (int at = 0; at < dumps.size(); at++) {
            Row dump = dumps.get(at);
            Landing landing = landings.get(at);
            if (landing == null || landing.engine() != null) {
                refusals.add(null);
                continue;
            }
            ManagedDatabase.Engine engine = Objects.requireNonNull(
                ManagedDatabase.Engine.forToken(dump.get(DatabaseDumpModel.ENGINE)), "a landing's engine");
            NewEngine wanted = new NewEngine(landing.serverId(), engine,
                engine.imageOf(dump.get(DatabaseDumpModel.IMAGE)), limits);
            refusals.add(verdicts.computeIfAbsent(wanted, each -> Optional.ofNullable(
                InstancePlacement.createRefusalOn(each.serverId(), kind, bucket,
                    DatabaseInstances.desiredSettings(each.host()), false))).orElse(null));
        }
        return refusals;
    }

    /** A new dedicated engine a restore into a new database would deploy, as its placement is judged. */
    private record NewEngine(int serverId, ManagedDatabase.@NonNull Engine engine, @Nullable String image,
                             @NonNull ResourceLimits limits) {

        /** @return the engine host restoreToNew's insert describes: persistent, not shared, the limits asked */
        @NonNull EngineHost host() {
            return EngineHost.created(this.engine, this.image, this.serverId, this.limits, false);
        }
    }

    /**
     * Restores the stored dump into the database it was taken from, after storing a fresh dump of that database (the
     * pre-restore backup, which the confirmation names) so the restore can itself be undone.
     *
     * @return the pre-restore dump's row, with what the engine's client said
     * @throws DomainRefusal {@code database_dump_source_gone}, {@code database_dump_kind_mismatch},
     *                       {@code database_busy}, {@code database_dump_unusable} or
     *                       {@code database_dump_whole_server}, each before anything is dumped or overwritten;
     *                       {@code database_restore_failed} when the load failed after the pre-restore dump
     * @throws UnsupportedOperationException for an ephemeral database its engine cannot restore; nothing was dumped
     */
    public static @NonNull Restored restoreInPlace(@NonNull DatabaseService service, int dumpId) {
        Row dump = requireDump(dumpId);
        Row database = sourceOf(dump);
        if (database == null) {
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_SOURCE_GONE,
                "dump " + dumpId + " names database " + dump.get(DatabaseDumpModel.DATABASE_ID) + ", which is gone")
                .asFinalReport();
        }
        requireSameKind(dump, database);
        requireRestorable(database);
        Path work = null;
        try {
            work = workDirectory(dumpId);
            // Fetched and verified before the content lock: a long first pass never holds a backup of it off.
            DumpSource plain = fetch(dump, work);
            ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
            requireOneDatabase(engine, database.get(DatabaseModel.NAME), plain);
            requireMemoryFor(database, engine, plain);
            Restored restored = replace(service, database, plain, () -> {
            });
            Blast.log("RESTORE: dump", dumpId, "restored in place into", database.get(DatabaseModel.NAME));
            return restored;
        } catch (IOException failed) {
            throw preparationFailed(failed);
        } finally {
            FileTrees.deleteQuietly(work);
        }
    }

    /**
     * Where an outside dump is read from: a file of an app's volumes or a site's own files, read through the file
     * manager's checks as the caller, or a file the panel's upload already staged.
     */
    public sealed interface OutsideDump {

        /** A file of a tree, by its path there. */
        record TreeFile(@NonNull FileRoot root, @NonNull String path) implements OutsideDump {
        }

        /** A file in a staging directory of its own ({@link DatabaseBackups#stagingDirectory}), which goes with it. */
        record Staged(@NonNull Path file) implements OutsideDump {
        }
    }

    /**
     * Restores an outside dump into the database in place: the dump is brought into the staging area and, when
     * gzip-compressed, inflated there, read once through its engine's load scan ({@link ManagedDatabase.Engine#loadScan}),
     * then under its content lock the one in-place restore runs, its pre-restore dump first.
     *
     * AIDEV-NOTE: the dump never passes through the heap: a tree file streams to the staging disk through the file
     * manager's bounded read, a gzip one inflates from there to there. Both writes are judged before they start
     * against {@code database.max_dump_mb} (a dump larger than any this database could dump is refused, nothing
     * transferred) and the staging disk's room ({@link DatabaseBackups#judgeRoom}), and watched as they write
     * ({@link ReservedDiskOutput}, the cap): an inflated size is known only once inflated. A dump is gzip by its first
     * two bytes, never by its name. Staging and scan run before the content lock, which holds only the load.
     *
     * @param fetched told once the dump is staged and readable, before the pre-restore dump
     * @return the pre-restore dump's row, with what the engine's client said
     * @throws DomainRefusal {@code database_dump_unusable} naming why the dump was not staged (over the cap, no room,
     *                       not a gzip stream it claims to be, a statement its load cannot hold);
     *                       {@code database_busy} or {@code database_dump_whole_server} before anything was dumped;
     *                       {@code database_restore_failed} when the load failed after the pre-restore dump
     * @throws UncheckedIOException when the pre-restore dump failed; nothing was loaded
     * @throws UnsupportedOperationException for an ephemeral database its engine cannot restore; nothing was dumped
     * @throws Violations    the file manager's refusal of the file (missing, not a file, not readable by the caller)
     */
    public static @NonNull Restored restoreOutsideInPlace(@NonNull DatabaseService service, @NonNull Row database,
                                                          @NonNull OutsideDump dump, @NonNull Runnable fetched) {
        String name = database.get(DatabaseModel.NAME);
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
        requireRestorable(database);
        Path work = null;
        try {
            Path directory = switch (dump) {
                case OutsideDump.Staged staged -> Objects.requireNonNull(staged.file().getParent(),
                    "a staged dump lies in its own staging directory");
                case OutsideDump.TreeFile tree -> DatabaseBackups.stagingDirectory("outside-");
            };
            work = directory;
            PsqlInputScan scan = engine == null ? null : engine.loadScan();
            DumpSource plain = staged(name, scan, dump, directory);
            requireOneDatabase(engine, name, plain);
            requireMemoryFor(database, engine, plain);
            if (scan != null) {
                requireLoadable(name, scan);
            }
            return replace(service, database, plain, fetched);
        } catch (IOException failed) {
            throw preparationFailed(failed);
        } finally {
            FileTrees.deleteQuietly(work);
        }
    }

    /** The first two bytes of every gzip member (RFC 1952). */
    private static final int GZIP_MAGIC_ONE = 0x1f;
    private static final int GZIP_MAGIC_TWO = 0x8b;

    /**
     * @param scan sees every byte of the plain dump once, as it is staged or after; null for none
     * @return the plain dump in {@code work}: the tree file read there, inflated when it is gzip
     */
    private static @NonNull DumpSource staged(@NonNull String name, @Nullable PsqlInputScan scan,
                                              @NonNull OutsideDump dump, @NonNull Path work) throws IOException {
        long cap = ManagedDatabase.maxDumpBytes();
        Path source = switch (dump) {
            case OutsideDump.Staged staged -> {
                // An upload is over before it is judged: refused here all the same, as the tree's file is.
                long size = Files.size(staged.file());
                if (size > cap) {
                    throw outsideUnusable(name, DumpOverCap.sized(name, size, cap).words());
                }
                yield staged.file();
            }
            case OutsideDump.TreeFile tree -> {
                InstanceFiles files = new InstanceFiles();
                InstanceFiles.Entry entry = files.stat(tree.root(), tree.path());
                if (entry == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
                }
                if (entry.size() > cap) {
                    throw outsideUnusable(name, DumpOverCap.sized(name, entry.size(), cap).words());
                }
                judgeStagingRoom(name, work, entry.size());
                Path read = work.resolve("source");
                files.readTo(tree.root(), tree.path(), read, cap);
                DurableFiles.restrictToOwner(read);
                yield read;
            }
        };
        if (!gzip(source)) {
            if (scan != null) {
                try (InputStream in = Files.newInputStream(source)) {
                    in.transferTo(scan);
                }
            }
            return DumpSource.file(source);
        }
        Path plain = work.resolve("inflated");
        long packed = Files.size(source);
        judgeStagingRoom(name, work, packed);
        Files.deleteIfExists(plain);
        Files.createFile(plain);
        DurableFiles.restrictToOwner(plain);
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(source)), 64 * 1024);
             OutputStream file = Files.newOutputStream(plain);
             OutputStream out = ReservedDiskOutput.onDiskOf(file, plain, name,
                 DatabaseBackups.DUMP_FREE_RESERVE_BYTES)) {
            byte[] chunk = new byte[64 * 1024];
            long written = 0;
            int read;
            while ((read = in.read(chunk)) != -1) {
                written += read;
                if (written > cap) {
                    // The cap bounds the dump a restore loads, so a .gz file is judged by what it unpacks to.
                    throw DumpOverCap.unpackedPast(name, packed, cap);
                }
                out.write(chunk, 0, read);
                if (scan != null) {
                    scan.write(chunk, 0, read);
                }
            }
        } catch (DumpOverCap refused) {
            throw outsideUnusable(name, refused.words());
        } catch (ZipException | EOFException broken) {
            // A stream that is no gzip past its first two bytes, or one cut short.
            throw outsideUnusable(name, HohenheimMicrocopy.VIOLATIONS.of("database_dump_gzip_broken"));
        }
        Files.delete(source);
        return DumpSource.file(plain);
    }

    /** @return whether the file starts as a gzip stream */
    private static boolean gzip(@NonNull Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.read() == GZIP_MAGIC_ONE && in.read() == GZIP_MAGIC_TWO;
        }
    }

    /** @throws DomainRefusal {@code database_dump_unusable} naming the statement the dump's load cannot hold */
    private static void requireLoadable(@NonNull String name, @NonNull PsqlInputScan scan) {
        RestoreFailure refused = scan.refusal();
        if (refused != null) {
            throw outsideUnusable(name, refused.words());
        }
    }

    /** Refuses a staging write its disk has no room for, in the dump's own words. */
    private static void judgeStagingRoom(@NonNull String name, @NonNull Path work, long bytes) throws IOException {
        try {
            DatabaseBackups.judgeRoom(name, work.toString(), Files.getFileStore(work).getUsableSpace(), bytes);
        } catch (DumpOverCap refused) {
            throw outsideUnusable(name, refused.words());
        }
    }

    /** @return {@code database_dump_unusable} for an outside dump, in words that say why */
    private static @NonNull DomainRefusal outsideUnusable(@NonNull String name, @NonNull Microcopy why) {
        return new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE, "outside dump for " + name
            + " refused", HohenheimMicrocopy.VIOLATIONS.of("database_dump_unusable_detail").withArg("reason", why))
            .asFinalReport();
    }

    /**
     * Refuses what an in-place restore refuses before anything is fetched: an ephemeral database whose engine restores
     * by restart, and one a dump or restore of which runs now (the lock still refuses a race it loses).
     *
     * @throws DomainRefusal {@code database_busy}
     * @throws UnsupportedOperationException for the ephemeral database
     */
    private static void requireRestorable(@NonNull Row database) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
        if (engine != null && engine.restoresByRestart()
                && Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            throw ManagedDatabase.ephemeralRestore(engine);
        }
        DatabaseContentLock.requireIdle(database.get(DatabaseModel.ID));
    }

    /**
     * THE in-place restore, once its dump was fetched, verified and judged before the lock: under the database's
     * content lock a fresh dump of the database, then the load.
     *
     * @param plain   the dump to load
     * @param fetched told once the lock is held, before the pre-restore dump
     * @return the pre-restore dump's row, with what the engine's client said
     * @throws IOException when the pre-restore dump fails; nothing was loaded
     * @throws DomainRefusal {@code database_restore_failed} naming what the failed load left, a load whose engine was
     *                       killed for memory named as such (EngineOutOfMemory)
     */
    private static @NonNull Restored replace(@NonNull DatabaseService service, @NonNull Row database,
                                             @NonNull DumpSource plain, @NonNull Runnable fetched)
            throws IOException {
        InstanceOperationLock.Contention refuse = InstanceOperationLock.Contention.REFUSE;
        return DatabaseContentLock.exclusive(database.get(DatabaseModel.ID), refuse, () -> {
            Row current = DatabaseBackups.requireCurrent(database);
            fetched.run();
            Row before = DatabaseBackups.backUpHeld(service, current, refuse);
            try {
                return new Restored(before, service.restoreFromFile(current, plain, refuse));
            } catch (UnsupportedOperationException | Violations refused) {
                // Refused before a byte moved (a redis without a persistent data volume, the engine instance's claim
                // held by another operation): the database is as it was, and the pre-restore dump stays stored.
                throw refused;
            } catch (IOException | RuntimeException failed) {
                throw restoreFailed(database, before, failed);
            }
        });
    }

    /**
     * Refuses a restore the engine serving the database has too little memory for, before anything is dumped or
     * loaded: what the engine needs for a dump of that size ({@link ManagedDatabase.Engine#restoreMemoryNeedMb})
     * against the memory limit its container runs with.
     *
     * AIDEV-NOTE: the Kumulus rehearsal (2026-12-06) restored a 2.3 GB mongodump into a database at the 512 MB
     * default: mongod was OOM-killed part way, the database left holding part of the dump. Refused here, the operator
     * raises the limit first and the database is never touched.
     *
     * @throws DomainRefusal {@code database_restore_memory_short} naming the limit, the need and where to set it
     */
    private static void requireMemoryFor(@NonNull Row database, ManagedDatabase.@Nullable Engine engine,
                                         @NonNull DumpSource plain) {
        requireMemoryFor(EngineHost.serving(database), database.get(DatabaseModel.NAME), engine, plain);
    }

    /** {@link #requireMemoryFor(Row, ManagedDatabase.Engine, DumpSource)} of the engine {@code name} lands on. */
    private static void requireMemoryFor(@NonNull EngineHost host, @NonNull String name,
                                         ManagedDatabase.@Nullable Engine engine, @NonNull DumpSource plain) {
        long size = plain.size();
        Integer need = engine == null ? null : engine.restoreMemoryNeedMb(size);
        if (need == null) {
            return;
        }
        Row instance = DatabaseInstances.ownedByRecord(host.ownerModel(), host.ownerId());
        long cap = instance == null ? 0 : InstanceCapacity.maximumMbOf(instance);
        if (cap <= 0 || cap >= need) {
            return;
        }
        throw new DomainRefusal(HohenheimRefusalReason.DATABASE_RESTORE_MEMORY_SHORT,
            "the engine of " + name + " runs with " + cap + " MB; a restore of this " + size + " byte dump needs "
                + need + " MB", HohenheimMicrocopy.VIOLATIONS.of("database_restore_memory_short_detail")
            .withArg("name", name).withArg("size", size).withArg("cap", ByteUnit.MEGABYTE.bytes(cap))
            .withArg("need", ByteUnit.MEGABYTE.bytes(need)).withArg("setting", memorySetting(host))
            .withArg("needMb", need)).asFinalReport();
    }

    /** @return where the memory of the engine serving a database is set: its own limit, or its server's */
    private static @NonNull Microcopy memorySetting(@NonNull EngineHost host) {
        return host.shared() ? HohenheimMicrocopy.VIOLATIONS.of("database_memory_setting_server")
            .withArg("server", host.name()) : HohenheimMicrocopy.VIOLATIONS.of("database_memory_setting_own");
    }

    /**
     * Refuses a dump that cannot go into ONE database before anything is dumped or created: a text dump creating or
     * connecting to a database of its own, an archive that is not this engine's or holds several databases.
     *
     * @throws DomainRefusal {@code database_dump_whole_server} naming the problem or counting the databases;
     *                       {@code database_dump_unusable} for a file that is no archive of the engine
     */
    private static void requireOneDatabase(ManagedDatabase.@Nullable Engine engine, @NonNull String name,
                                           @NonNull DumpSource plain) throws IOException {
        if (engine == null) {
            // An engine this build does not know: its load refuses it.
            return;
        }
        String statement = engine.databaseSwitchIn(plain);
        if (statement != null) {
            // The statement is the uploader's own dump, quoted back so they can find it.
            String quoted = statement.length() <= QUOTED_STATEMENT ? statement
                : statement.substring(0, QUOTED_STATEMENT) + "...";
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_WHOLE_SERVER,
                "the dump for " + name + " creates or connects to a database of its own: " + quoted,
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_whole_server_detail")
                    .withArg("name", name).withArg("statement", quoted)).asFinalReport();
        }
        Set<String> archived;
        try {
            archived = engine.archivedDatabases(plain);
        } catch (MongoArchive.Unreadable unreadable) {
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE,
                "the dump for " + name + " is " + unreadable.getMessage(),
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_unusable_detail")
                    .withArg("reason", unreadable.words())).asFinalReport();
        }
        if (archived != null && archived.size() > 1) {
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_WHOLE_SERVER,
                "the dump for " + name + " holds " + archived.size() + " databases",
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_several_databases_detail")
                    .withArg("name", name).withArg("count", archived.size())).asFinalReport();
        }
    }

    private static @NonNull UncheckedIOException preparationFailed(@NonNull IOException failed) {
        return new UncheckedIOException(new IOException(HohenheimViolations.textOf(loadProblem(failed))));
    }

    private static @NonNull Microcopy loadProblem(@NonNull Exception failed) {
        Microcopy reason = RestoreFailure.wordsOf(failed);
        if (reason != null) return reason;
        if (failed instanceof BackupStorages.Failure storage) return storage.words();
        Microcopy cap = DumpOverCap.wordsOf(failed);
        return cap == null ? HohenheimMicrocopy.VIOLATIONS.of("database_restore_check") : cap;
    }

    /**
     * The refusal of a failed in-place load, in words that say what the database holds now: as it was (an engine that
     * loads in one transaction), or each table or collection the load reached dropped and maybe partly loaded, or
     * possibly mixed; the last two name the pre-restore dump to recover from.
     */
    private static @NonNull DomainRefusal restoreFailed(@NonNull Row database, @NonNull Row before,
                                                        @NonNull Exception failed) {
        String name = database.get(DatabaseModel.NAME);
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
        EngineOutOfMemory killed = EngineOutOfMemory.in(failed);
        if (killed != null) {
            // Killed for memory: named as such, with the limit it was killed at and the setting to raise.
            Microcopy words = HohenheimMicrocopy.VIOLATIONS.of("database_restore_out_of_memory_detail")
                .withArg("name", name).withArg("cap", killed.capBytes())
                .withArg("setting", memorySetting(EngineHost.serving(database)))
                .withArg("before", before.get(DatabaseDumpModel.CREATED_AT))
                .withArg("dump", String.valueOf((Object) before.get(DatabaseDumpModel.ID)));
            return new DomainRefusal(HohenheimRefusalReason.DATABASE_RESTORE_FAILED,
                "in-place restore of " + name + " failed for want of memory (OOMKilled) after pre-restore dump "
                    + before.get(DatabaseDumpModel.ID), words).asFinalReport();
        }
        // An engine this build does not know is judged the least it can promise.
        ManagedDatabase.FailedLoad left = engine == null ? ManagedDatabase.FailedLoad.MIXED : engine.failedLoad();
        boolean confirmed = failed instanceof RestoreFailure report && report.confirmed();
        // A lost reply can follow COMMIT. Only a confirmed script failure establishes rollback.
        if (left == ManagedDatabase.FailedLoad.ROLLED_BACK && !confirmed) {
            left = ManagedDatabase.FailedLoad.SWAPPED_WHOLE;
        }
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(left.wordsKey()).withArg("name", name);
        words = words.withArg("reason", loadProblem(failed));
        if (left.namesPreRestoreDump()) {
            words = words.withArg("before", before.get(DatabaseDumpModel.CREATED_AT))
                .withArg("dump", String.valueOf((Object) before.get(DatabaseDumpModel.ID)));
        }
        DomainRefusal refusal = new DomainRefusal(HohenheimRefusalReason.DATABASE_RESTORE_FAILED,
            "in-place restore of " + name + " failed (" + left + ") after pre-restore dump "
                + before.get(DatabaseDumpModel.ID), words);
        return confirmed ? refusal.asFinalReport() : refusal;
    }

    /**
     * Destroys the record a failed restore into a new database created, by its id.
     *
     * @throws DomainRefusal {@code database_restore_failed} naming both failures when it cannot be removed
     */
    private static void removeHalfRestored(@NonNull DatabaseService service, int createdId, @NonNull String name,
                                           @NonNull Exception failed) {
        try {
            service.destroyById(createdId, true);
        } catch (IOException | RuntimeException cleanup) {
            String reason = HohenheimViolations.reasonOf(failed);
            String left = HohenheimViolations.reasonOf(cleanup);
            Blast.log("RESTORE: could not remove the half-restored database", name, ":", left);
            // A restore is an operator's act: the refusal names both real causes, redacted; a tenant's history
            // projection (RestoreRunWords) keeps only the safe words.
            Microcopy causes = ConsoleRedaction.redactWords(Microcopy.concat(List.of(Microcopy.literal(reason),
                Microcopy.literal(" ("), Microcopy.literal(left), Microcopy.literal(")"))),
                ConsoleRedaction.Secrets.NONE);
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_RESTORE_FAILED,
                "restore into new database " + name + " failed (" + reason + ") and it could not be removed: " + left,
                HohenheimMicrocopy.VIOLATIONS.of("database_restore_new_cleanup_failed_detail")
                    .withArg("name", name).withArg("reason", causes != null ? causes : loadProblem(failed)));
        }
    }

    /**
     * Loads a verified dump into a database of the same kind through the one restore lane.
     *
     * @return the recognised document tally or an empty string
     * @throws DomainRefusal {@code database_dump_kind_mismatch} for a database of another engine
     */
    static @NonNull String load(@NonNull DatabaseService service, @NonNull Row dump, @NonNull Row database,
                                @NonNull DumpSource plain) throws IOException {
        requireSameKind(dump, database);
        return service.restoreFromFile(database, plain, InstanceOperationLock.Contention.REFUSE);
    }

    /** @throws DomainRefusal {@code database_dump_kind_mismatch} unless the dump and the database share an engine */
    static void requireSameKind(@NonNull Row dump, @NonNull Row database) {
        Object dumped = dump.get(DatabaseDumpModel.ENGINE);
        Object target = database.get(DatabaseModel.ENGINE);
        if (!Objects.equals(dumped, target)) {
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_KIND_MISMATCH,
                "dump " + dump.get(DatabaseDumpModel.ID) + " is " + dumped + ", the database is " + target,
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_kind_mismatch_detail")
                    .withArg("dump", String.valueOf(dumped)).withArg("database", String.valueOf(target)))
                .asFinalReport();
        }
    }

    /** @throws DomainRefusal {@code database_dump_unusable} for a dump that is gone or not complete */
    private static @NonNull Row requireDump(int dumpId) {
        Row dump = Models.get(DatabaseDumpModel.class).findById(dumpId);
        if (dump == null || !DatabaseDumpModel.isRestorable(dump)) {
            throw unusable(dumpId, "it is not complete");
        }
        return dump;
    }

    private static ManagedDatabase.@NonNull Engine engineOf(@NonNull Row dump) {
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(dump.get(DatabaseDumpModel.ENGINE));
        if (engine == null) {
            throw unusable(dump.get(DatabaseDumpModel.ID), "its engine '" + dump.get(DatabaseDumpModel.ENGINE)
                + "' is unknown");
        }
        return engine;
    }

    private static @Nullable Row sourceOf(@NonNull Row dump) {
        Integer databaseId = dump.get(DatabaseDumpModel.DATABASE_ID);
        return databaseId == null ? null : Models.get(DatabaseModel.class).findById(databaseId);
    }

    /** @throws DomainRefusal {@code database_dump_unusable} naming why the artifact cannot be used */
    private static @NonNull DumpSource fetch(@NonNull Row dump, @NonNull Path work) {
        try {
            return DatabaseBackups.openVerified(dump, work);
        } catch (IOException refused) {
            throw new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE,
                "could not read dump " + dump.get(DatabaseDumpModel.ID),
                HohenheimMicrocopy.VIOLATIONS.of("database_dump_unusable_detail")
                    .withArg("reason", loadProblem(refused))).asFinalReport();
        }
    }

    private static @NonNull DomainRefusal unusable(Object dumpId, @NonNull String why) {
        return new DomainRefusal(HohenheimRefusalReason.DATABASE_DUMP_UNUSABLE, "dump " + dumpId + ": " + why,
            HohenheimMicrocopy.VIOLATIONS.of("database_dump_unusable_detail")
                .withArg("reason", why)).asFinalReport();
    }

    private static @NonNull Path workDirectory(int dumpId) throws IOException {
        return DatabaseBackups.stagingDirectory("restore-" + dumpId + "-");
    }
}
