package be.elevenways.hohenheim.server.database;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.ContainerSettings;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.host.StorageNeed;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.HostPreparation;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SnapshotPause;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.CommandWords;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The instance kind a MANAGED DATABASE's engine container lowers onto: an
 * operator-authored, egress-denied engine reachable on a loopback published port. The
 * DATABASE record keeps the product half (name, credentials, backups, site attachments)
 * and OWNS this instance through the GeneratedRows attribution -- it is written
 * exclusively by {@link DatabaseInstances} inside the database's system scope, and
 * {@link #generatedOnly()} makes a standalone create of this kind a named refusal.
 *
 * Three DECLARED workload-shape differences, none reachable from any settings form:
 * {@link #tenantAuthored()} is false (databases are an operator tier, like site
 * containers), the driver declares {@link Egress#NONE} (an engine has no legitimate
 * outbound-initiated traffic, so an exfiltrating one finds the door closed), and the
 * hardening profile comes from the ENGINE's own measured declaration
 * ({@link ManagedDatabase.Engine#hardening()}) rather than a tier constant.
 *
 * AIDEV-NOTE: the engine's data directory is a Hohenheim FOLDER of the one volume mechanism (InstanceVolumes), the
 * declared volume {@link #DATA_FOLDER} that DatabaseInstances declares on the engine instance; the kind prefers its
 * folders overwritten in place ({@link #volumesOverwrittenInPlace}), so a new one is marked before the engine's first
 * file. An engine an older Hohenheim deployed keeps its data in a Docker named volume, named in the settings'
 * {@link #LEGACY_DATA_VOLUME} key: its deploy is refused until the move carries it ({@code ContainerVolumeMoves},
 * {@code volume_move}), exactly as a container app's.
 */
public final class DatabaseContainerKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("database_container");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /** Lowercase {@link ManagedDatabase.Engine} token; decides port, data path and hardening. */
    public static final StringField ENGINE = SETTINGS_SCHEMA.addField(
        StringField.builder().name("engine").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("engine")).build());

    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(InstanceKindFields.image());

    /**
     * The settings key an older Hohenheim kept the engine's Docker named volume in: read only to move it onto the
     * engine's folder ({@link #namedVolumesToMove}), never written for a new engine.
     */
    public static final String LEGACY_DATA_VOLUME = "data_volume";

    /** The name of the engine's data folder, the one volume a persistent engine declares. */
    public static final String DATA_FOLDER = "data";

    public static final BooleanField EPHEMERAL = SETTINGS_SCHEMA.addField(
        BooleanField.builder("ephemeral").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ephemeral")).build());

    /**
     * Whether the container is a SHARED engine (a {@code DatabaseEngineModel} row's)
     * hosting many logical databases, which books the engine's shared footprint
     * ({@link ManagedDatabase.Engine#sharedFootprintMb()}) rather than one database's.
     */
    public static final BooleanField SHARED = SETTINGS_SCHEMA.addField(
        BooleanField.builder("shared").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("placement")).build());

    public static final StringField COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name("command")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_command"))
            .validator(CommandWords::refuseUnbalanced).build());

    // secret(): redacted on derived surfaces (revisions, activity), like every env map.
    // The engine's environment never lives here -- passwords, root user and init database
    // all ride the instance-variable secret lane (encrypted column) and merge into the env
    // at deploy; see DatabaseInstances. Rows an older controller wrote are sealed at boot.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /**
     * How many connections a SHARED server takes at once; null is worked out from its memory
     * ({@link ManagedDatabase.ConnectionRules#workedOut}). Given on the container's start command, so a changed one is
     * used from the server's next restart.
     */
    public static final IntegerField CONNECTION_LIMIT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("connection_limit")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("connection_limit"))
            .help(HohenheimMicrocopy.HELP.of("connection_limit")).build());

    /** How much memory (MB) a server that is told nothing keeps its data in. */
    static final int OWN_CACHE_MB = 128;

    /** The cache (MB) the connections an engine carries in 1 GiB were reckoned beside: a quarter of it. */
    private static final int RECKONED_CACHE_MB = 256;

    /** The most (MB) a server is told to keep its data in: 1 TiB, far under what the engine takes. */
    static final int MOST_CACHE_MB = 1024 * 1024;

    /**
     * How much memory (MB) a SHARED server keeps its data in ({@link ManagedDatabase.Engine#takesCache}); null is a
     * quarter of its memory, never under the engine's own. Used from the server's next restart, as
     * {@link #CONNECTION_LIMIT} is.
     */
    public static final IntegerField CACHE_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("cache_mb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cache_mb"))
            .help(HohenheimMicrocopy.HELP.of("cache_mb")).build());

    /** The processes a server holds beside one per connection: its own background work and what we run in it. */
    private static final int PROCESSES_BESIDE = 64;

    /** The numbers a person sets on the server itself, which no owner's record carries. */
    static final List<IntegerField> OWN_NUMBERS = List.of(CONNECTION_LIMIT, CACHE_MB);

    /** Size cap for an ephemeral (tmpfs) data mount: 1 GiB -- generous for tests and small
     *  preview databases, while bounding RAM use (tmpfs only consumes RAM for live data). */
    public static final long EPHEMERAL_DATA_SIZE_BYTES = ByteUnit.GIGABYTE.factor();

    // Which engine, which image and whether the data survives a restart are the decisions;
    // the rest is what DatabaseService writes for you.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.RUNTIME,
            HohenheimFormSections.limitsNote(),
            List.of(SHARED.getName(), COMMAND.getName(), CONNECTION_LIMIT.getName(), CACHE_MB.getName(),
                ENVIRONMENT_VARIABLES.getName(), MEMORY_LIMIT_MB.getName(), CPU_LIMIT.getName())));
    }

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** An older Hohenheim kept a persistent engine's data in the named volume its settings' data_volume names. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.MOVED; }

    @Override
    public @NonNull String getDisplayName() { return "Database container"; }

    @Override
    public Icon getIcon() { return Icon.of("database"); }

    @Override
    public BadgeColor color() { return ColorHue.BLUE; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public boolean tenantAuthored() { return false; }

    /** Written exclusively by {@link DatabaseInstances} inside the database's system scope. */
    @Override
    public boolean generatedOnly() { return true; }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return DockerInstanceRuntime.onHost(serverName, this.egress());
    }

    /** An engine opens no connection of its own: an exfiltrating one finds the door closed. */
    @Override
    public @NonNull Egress egress() {
        return Egress.NONE;
    }

    /**
     * Its data directory is its declared folder ({@link InstanceVolumes}), bound into the container, or a tmpfs for an
     * ephemeral engine.
     */
    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        ManagedDatabase.Engine engine = engineOf(settings);

        String image = engine.imageOf(settings.get(IMAGE.getName()));

        Map<String, Long> tmpfs = new LinkedHashMap<>();
        Map<String, String> binds = Map.of();
        if (isEphemeral(settings)) {
            tmpfs.put(engine.dataPath(image), EPHEMERAL_DATA_SIZE_BYTES);
        } else {
            binds = InstanceVolumes.declaredMounts(instanceId);
        }

        // Loopback/tcp/no-fixed-port: the record-after shape. Host processes dial the
        // published port; a Docker site joins the link network and dials engine.port.
        PortPublication publication =
            new PortPublication(engine.port, PortPublication.TCP, false, null, null);

        InstanceSpec.Builder spec = ContainerSettings.spec(instanceId, image, withProcesses(settings),
                defaultFootprintMb(settings), engine.hardening())
            .binds(binds)
            .publication(publication)
            .tmpfs(tmpfs);
        // The engine's own command wins over a "command" an older controller stored in the settings (redis's used to
        // spell its password into the container's Cmd), so a restart of such an instance already runs without it.
        List<String> command = engine.containerCommand();
        if (command == null) {
            command = numbersCommand(settings);
        }
        if (command != null) {
            spec.command(command);
        }
        return spec.build();
    }

    /**
     * The settings with the process limit a server of this many connections needs, where that is more than a container
     * may hold by itself.
     *
     * AIDEV-NOTE: each connection is a process of PostgreSQL's and a thread of MySQL's, and the kernel counts both.
     * Measured 2027-01-01, pgvector pg19: 740 connections (what 6 GiB gives) under the usual 512 end in "could not fork
     * new process for connection", under 780 all work; 481 working ones held 492 processes.
     */
    private static @NonNull Map<String, Object> withProcesses(@NonNull Map<String, Object> settings) {
        Integer connections = connections(settings);
        if (connections == null || connections + PROCESSES_BESIDE <= ContainerHardening.pidsLimit()) {
            return settings;
        }
        Map<String, Object> raised = new LinkedHashMap<>(settings);
        raised.put(InstanceKindFields.PROCESS_LIMIT, connections + PROCESSES_BESIDE);
        return raised;
    }

    /** @return the start command giving a server its numbers; null where the engine keeps its own by itself */
    private static @Nullable List<String> numbersCommand(@NonNull Map<String, Object> settings) {
        List<String> command = new ArrayList<>();
        Integer connections = connections(settings);
        ManagedDatabase.ConnectionRules rules = connectionRules(settings);
        if (connections != null && rules != null
                && (connections != rules.own() || settings.get(CONNECTION_LIMIT.getName()) != null)) {
            command.addAll(engineOf(settings).connectionLimitCommand(connections));
        }
        Integer cache = cacheMb(settings);
        if (cache != null && (cache != OWN_CACHE_MB || settings.get(CACHE_MB.getName()) != null)) {
            command.addAll(engineOf(settings).cacheCommand(cache, memoryMb(settings)));
        }
        return command.isEmpty() ? null : command;
    }

    /** @return what a shared server of these settings takes as its number, null where Hohenheim sets none */
    static ManagedDatabase.@Nullable ConnectionRules connectionRules(@NonNull Map<String, Object> settings) {
        ManagedDatabase.Engine engine = engineOf(settings);
        return RawValues.isOn(settings, SHARED)
            ? engine.connectionRules(engine.imageOf(settings.get(IMAGE.getName()))) : null;
    }

    /** @return how many connections a server of these settings starts with; null where Hohenheim sets none */
    static @Nullable Integer connections(@NonNull Map<String, Object> settings) {
        Integer set = RawValues.parsedInt(settings.get(CONNECTION_LIMIT.getName()));
        ManagedDatabase.ConnectionRules rules = connectionRules(settings);
        return rules == null ? null : set != null ? set : Integer.valueOf(workedOut(rules, settings));
    }

    /**
     * The number of connections worked out from the memory of these settings that its cache leaves.
     *
     * AIDEV-NOTE: measured 2027-01-01, pgvector pg19 with every connection sorting 40,000 rows at once over more data
     * than its cache, the kernel's own file cache left out: 97 held 631 MB of 1 GiB, 225 held 1448 MB of 2 GiB, 481
     * held 2374 MB of 4 GiB. Nothing was killed or refused.
     */
    static int workedOut(ManagedDatabase.@NonNull ConnectionRules rules, @NonNull Map<String, Object> settings) {
        Integer cache = cacheMb(settings);
        return rules.workedOut(memoryMb(settings) - Math.max(0, (cache == null ? 0 : cache) - RECKONED_CACHE_MB));
    }

    /** @return the memory (MB) a server of these settings starts keeping its data in; null where Hohenheim sets none */
    static @Nullable Integer cacheMb(@NonNull Map<String, Object> settings) {
        if (!RawValues.isOn(settings, SHARED) || !engineOf(settings).takesCache()) {
            return null;
        }
        Integer set = RawValues.parsedInt(settings.get(CACHE_MB.getName()));
        return set != null ? set : Integer.valueOf(Math.max(OWN_CACHE_MB, memoryMb(settings) / 4));
    }

    /** @return the memory (MB) a server of these settings may use */
    static int memoryMb(@NonNull Map<String, Object> settings) {
        Integer limit = RawValues.parsedInt(settings.get(MEMORY_LIMIT_MB.getName()));
        return limit != null ? limit : new DatabaseContainerKind().defaultFootprintMb(settings);
    }

    /** A persistent engine's data directory is a declared folder. */
    @Override
    public boolean supportsVolumes() {
        return true;
    }

    /** Its root holds no CAP_SYS_ADMIN to remount with (ContainerHardening). */
    @Override
    public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) {
        return true;
    }

    /**
     * A database rewrites its files in place, which copy-on-write fragments: its folders are made overwritten in place
     * where the host's storage can, and said to copy on write where it cannot (ZFS), never refused for it.
     */
    @Override
    public boolean volumesOverwrittenInPlace() {
        return true;
    }

    /** A database server or a dedicated database goes whole onto an area with fast synchronous writes where one is. */
    @Override
    public @NonNull StorageNeed storageNeed() {
        return StorageNeed.FAST_WRITES;
    }

    /** A persistent engine needs a host whose volume root can quota and snapshot; an ephemeral one places anywhere. */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        InstanceKindHandler.requireFolderStorageWhenDeclared(serverName, this.getLabel(),
            declaresVolumes || !isEphemeral(settings));
    }

    /**
     * Materialize the data folder before the engine binds it, after refusing an engine whose named volume is not moved
     * yet. The engine makes its own files: no image file is laid in.
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        ContainerVolumeMoves.requireMoved(this, instanceId, settings);
        InstanceVolumes.materializeAll(instanceId, serverName, null);
        return Map.of();
    }

    /** Its engine's image pulled onto the host's daemon, as the engine's create pulls it, when that daemon lacks it. */
    @Override
    public @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                    @Nullable Row runtimeImage) {
        ManagedDatabase.Engine engine = engineOf(settings);
        return HostPreparation.dockerImage(serverName, engine.imageOf(settings.get(IMAGE.getName())));
    }

    /**
     * AIDEV-NOTE: a running engine is STOPPED for its folder's snapshot instant, every engine alike. What a snapshot of
     * a running engine's folder would hold: PostgreSQL's and MySQL/InnoDB's files as after a power cut, which their
     * write-ahead logs recover (the one folder is snapshotted atomically); MongoDB's WiredTiger files the same through
     * its journal; Redis's last RDB/AOF write, which may lose what came after it. None states a pause Hohenheim can ask
     * without holding a session open across the instant (FLUSH TABLES WITH READ LOCK, pg_backup_start, fsyncLock), so
     * none is snapshotted running: never weaker than a stopped engine. A database's backup of its own is its dump
     * (DatabaseBackups), not this.
     */
    @Override
    public @NonNull SnapshotPause snapshotPause(@NonNull Row instance, @Nullable GamePackage declared) {
        return SnapshotPause.STOPPED;
    }

    /** The named volume an older Hohenheim deployed the engine on, under its data folder's name. */
    @Override
    public @NonNull Map<String, NamedVolume> namedVolumesToMove(int instanceId, @NonNull Map<String, ?> settings) {
        String daemonName = trimmed(settings.get(LEGACY_DATA_VOLUME));
        if (daemonName.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> typed = new LinkedHashMap<>();
        settings.forEach(typed::put);
        ManagedDatabase.Engine engine = engineOf(typed);
        return Map.of(DATA_FOLDER, new NamedVolume(daemonName,
            engine.dataPath(engine.imageOf(typed.get(IMAGE.getName())))));
    }

    @Override
    public @NonNull Map<String, Object> withoutNamedVolumes(@NonNull Map<String, ?> settings) {
        Map<String, Object> copy = new LinkedHashMap<>();
        settings.forEach(copy::put);
        copy.remove(LEGACY_DATA_VOLUME);
        return copy;
    }

    /**
     * A database engine's admitted memory, PER ENGINE
     * ({@link ManagedDatabase.Engine#footprintMb(boolean)}, which carries the measurements and
     * the rule behind them) -- an engine states no reservation, so its charge is its cap and this
     * is also the cgroup ceiling the engine actually gets when the operator declares no
     * {@code memory_limit_mb}.
     *
     * AIDEV-NOTE: this deliberately does NOT go through {@link #engineOf}, which throws
     * Violations on an unknown token. {@code InstanceCapacity} calls this from a write
     * hook where a throw would refuse the write outright, so an unrecognised engine books
     * the LARGEST declared footprint instead: over-booking costs a little host budget,
     * under-booking hands a workload a cgroup ceiling below its own startup peak.
     *
     * AIDEV-NOTE: the PERSISTENCE SHAPE is read through {@link #isEphemeral}, the same
     * predicate {@link #specFor} mounts the data directory by -- one declaring home, so
     * the number booked can never describe a shape the container does not run in.
     */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        try {
            ManagedDatabase.Engine engine = engineOf(settings);
            if (RawValues.isOn(settings, SHARED) && engine.supportsLogicalDatabases()) {
                return engine.sharedFootprintMb();
            }
            return engine.footprintMb(isEphemeral(settings));
        } catch (Violations unknownEngine) {
            return ManagedDatabase.Engine.maxFootprintMb();
        }
    }

    /** Waits until the engine answers its readiness probe, as its deploy does (DatabaseInstances.awaitServing). */
    @Override
    public void awaitServing(int instanceId) throws IOException {
        DatabaseInstances.awaitServing(instanceId);
    }

    /** Asks the engine itself whether it accepts connections (DatabaseInstances.serving). */
    @Override
    public @NonNull Serving serving(int instanceId) {
        return DatabaseInstances.serving(instanceId);
    }

    /**
     * THE persistence decision for a database container: its data directory is a tmpfs
     * (charged to the container's own cgroup) rather than its folder.
     */
    static boolean isEphemeral(@NonNull Map<String, Object> settings) {
        return RawValues.isOn(settings, EPHEMERAL);
    }

    /**
     * @throws Violations naming the engine when the settings carry an unknown token --
     *         never a silent default, which would run the WRONG image on the wrong port
     */
    static ManagedDatabase.@NonNull Engine engineOf(@NonNull Map<String, Object> settings) {
        String token = trimmed(settings.get("engine"));
        ManagedDatabase.Engine engine = ManagedDatabase.Engine.forToken(token);
        if (engine == null) {
            throw Violations.ofField("settings.engine", token,
                HohenheimMicrocopy.VIOLATIONS.of("database_engine_unknown")
                    .withArg("engine", token));
        }
        return engine;
    }
}
