package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.StateBadge;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RelatedPage;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.database.EngineConnections;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Labels;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.CmsTemplateIds;
import be.elevenways.zenit.cms.common.render.table.RecordLink;
import be.elevenways.zenit.cms.common.render.table.RecordLinksCell;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ResourceAuthority;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodeOperations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.builtin.ItemListWidget;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import be.elevenways.zenit.widget.common.data.WidgetItem;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The managed-database tier's parts: the operator's databases, their /manage twin and the shared engines (stage 4
 * contract 10). Create provisions in the background, the resource ceilings are the only columns an update writes,
 * and every delete is a domain operation whose "still in use" refusal is its availability. The writes themselves, and
 * the name rule they check, are {@link DatabaseWrites}'; this class only declares the panel.
 *
 * AIDEV-NOTE: the /manage twin is a NARROWING, never a gate of its own: its rows are the databases the caller may view
 * ({@link TenantScopes#DATABASES}), it allocates through the tenant funnel ({@link TenantDatabases#allocate}) and
 * edits nothing; {@code TenantWrites.DATABASE_TENANT_WRITABLE} stays empty, so no tenant-originated COLUMN write reaches
 * a stored database row whatever a grant says. The delete and the password change are the same operations on both
 * twins: the delete demands {@code destroy} on the record and the password change {@code manage} (its store runs as
 * the authorized continuation of that gate), both of which an operator holds on every one.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class DatabaseParts {

    static final SubjectType<Row> DATABASE = SubjectType.record(DatabaseModel.REF);
    static final SubjectType<Row> ENGINE = SubjectType.record(DatabaseEngineModel.REF);

    /**
     * The list's virtual columns: where a database runs, the project it is made for, what uses it, its newest dump.
     *
     * AIDEV-NOTE: the apps column is never named like the create form's used_by entry: a binding hiding that entry
     * from a reader with no app to attach (DatabaseCreateChoices.bindings) would hide a cell of the same name.
     */
    private static final String RUNS_ON_COLUMN = "runs_on";
    private static final String PROJECT_COLUMN = "project";
    private static final String USED_BY_COLUMN = "used_by_apps";
    private static final String LAST_BACKUP_COLUMN = "last_backup";
    /**
     * What a database or engine is doing ({@link DatabaseVerdict}), where the stored lifecycle status used to read:
     * "Active" only says provisioning finished. The stored status stays a hidden, filterable column.
     */
    private static final String STATE_COLUMN = "state";
    /** A newest dump older than the nightly 03:00 run plus half a day of slack means the backups stopped. */
    static final Duration BACKUP_OVERDUE_AFTER = Duration.ofHours(36);

    /** The virtual column counting the managed databases living on an engine. */
    private static final String DATABASES_COLUMN = "databases";

    /** The virtual column saying who may use a database server: everyone, or the one project it belongs to. */
    private static final String WHO_COLUMN = "who_may_use";

    /** The virtual column saying the image a database server runs, also where its row names none. */
    private static final String RUNNING_IMAGE_COLUMN = "running_image";

    /** The virtual column naming a database server's kind in words, drawn under its name. */
    private static final String KIND_TEXT_COLUMN = "kind_text";

    /** Request memo of the project each database server belongs to: one read of their grants per rendered list. */
    private static final IdentifierKey<Map<Integer, Row>> ENGINE_OWNERS =
        IdentifierKey.of("hohenheim", "database_engine_owners");

    /** Request memo of every engine's database count: one grouped aggregate per rendered list. */
    private static final IdentifierKey<Map<Integer, Long>> DATABASE_COUNTS =
        IdentifierKey.of("hohenheim", "database_engine_database_counts");
    /** The database servers' names by id, read once per request for a page's lines under the names. */
    private static final IdentifierKey<Map<Integer, String>> ENGINE_NAMES =
        IdentifierKey.of("hohenheim", "database_engine_names");

    /** The create verb in the Databases page's words: the operator's list button and form heading, the twin's submit. */
    private static final Microcopy CREATE_TITLE = HohenheimMicrocopy.DATABASE.of("create_title");

    /** The twin's list button and form heading (board FO135 New-Database): "New database", created by its submit. */
    private static final Microcopy NEW_TITLE = HohenheimMicrocopy.DATABASE.of("new_title");

    /** Every project the reader sees, by name: the project a database is made for, or a database server is only for. */
    private static final OptionSource<Integer> PROJECTS = OptionSource.dynamic(context -> Projects.optionsOf(
        Projects.visibleTo(context.accessContext()), id -> id));

    /**
     * The operator's create and resize form, in the order of the project's New database (board FO135 New-Database):
     * the project it is made for first, since it decides what else is asked, the name beside the app that uses it, the
     * kind beside the server it goes on and where it lives, in the twin's words (DatabaseCreateChoices' entries); the
     * operator's own questions after, asked only while no project is chosen, which derives them
     * (DatabaseCreateChoices.askedWithoutProject).
     */
    private static final FormSpec ADMIN_FORM = DatabaseCreateChoices.askedWithoutProject(FormSpec.builder()
        .createTitle(CREATE_TITLE)
        // The project it is made for: then made as that project's, through the one allocation funnel, on the server
        // named or the project's default of its kind (DatabaseCreateChoices.createAsOperator).
        .add(Select.of(DatabaseRecordWrites.PROJECT).options(PROJECTS).clearable(true).build())
        .add(DatabaseCreateChoices.nameEntry())
        .add(DatabaseCreateChoices.usedByEntry())
        .add(DatabaseCreateChoices.kindEntry())
        // Which database server of its kind, for a shared one. Blank means the project's default, else the general
        // server of its kind on its host, created on demand. The host follows from the server named, so the pick waits
        // on the kind alone, and opens on the project's default of it once both are chosen.
        .add(DatabaseCreateChoices.operatorServerEntry())
        .add(DatabaseCreateChoices.whereEntry())
        // See InstanceParts: a host is enrolled deliberately, never inline.
        .add(RelationPick.of(DatabaseModel.HOST_ID, HostModel.MODEL_ID).creatable(false).build())
        .add(DatabaseModel.DB_NAME)
        .add(DatabaseModel.DB_USER)
        .add(DatabaseModel.DB_PASSWORD)
        .add(DatabaseModel.IMAGE)
        .add(DatabaseModel.EPHEMERAL)
        .add(DatabaseModel.MEMORY_LIMIT_MB)
        .add(DatabaseModel.CPU_LIMIT)
        .add(DatabaseModel.STATUS)
        .add(DatabaseModel.FAILURE_REASON)
        // Where its dumps go and how many it keeps (board FO128 screen 5b); both empty follow the server's settings.
        .add(RelationPick.of(DatabaseModel.BACKUP_TARGET_ID, BackupTargetModel.MODEL_ID).creatable(false)
            .clearable(true)
            // Under the picker, whether the storage its dumps go to shares drives with its data (AreaStorages).
            .help(record -> record instanceof Row database ? AreaStorages.besideDumps(database) : null).build())
        .add(DatabaseModel.DUMPS_KEPT)
        // The board's lines: the name beside the app that uses it, the kind beside the server it goes on.
        .row(DatabaseModel.NAME.getName(), DatabaseRecordWrites.USED_BY.getName())
        .row(DatabaseModel.ENGINE.getName(), DatabaseModel.ENGINE_ID.getName())
        .section(FormSection.of("backups", HohenheimMicrocopy.INSTANCE.of("backups"),
            DatabaseModel.BACKUP_TARGET_ID.getName(), DatabaseModel.DUMPS_KEPT.getName()))
        // A managed database is an engine, a database name and its credentials. The image override, the
        // ephemeral flag and the resource ceilings all have defaults.
        .section(FormSection.advanced(
            DatabaseModel.IMAGE.getName(),
            DatabaseModel.EPHEMERAL.getName(),
            DatabaseModel.MEMORY_LIMIT_MB.getName(),
            DatabaseModel.CPU_LIMIT.getName()))
        // The server is a shared record's alone, the ceilings a dedicated one's alone.
        .showWhen(DatabaseModel.ENGINE_ID.getName(), DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED)
        .showWhen(DatabaseModel.MEMORY_LIMIT_MB.getName(), DatabaseModel.PLACEMENT.getName(),
            DatabaseModel.PLACEMENT_DEDICATED)
        .showWhen(DatabaseModel.CPU_LIMIT.getName(), DatabaseModel.PLACEMENT.getName(),
            DatabaseModel.PLACEMENT_DEDICATED))
        .build();

    /** The engine create and resize form. */
    private static final FormSpec ENGINE_FORM = FormSpec.builder()
        .add(DatabaseEngineModel.NAME)
        .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(DatabaseEngineModel.ENGINE))
        // Who may use it (board FO135 New-Database-Server): every project, or the one it belongs to.
        .add(DatabaseEngineModel.FOR_EVERYONE)
        .add(Select.of(DatabaseRecordWrites.ONLY_FOR).options(PROJECTS).clearable(true).build())
        .showWhen(DatabaseRecordWrites.ONLY_FOR.getName(), DatabaseEngineModel.FOR_EVERYONE.getName(), "false")
        .add(DatabaseEngineModel.ROOT_USER)
        .add(DatabaseEngineModel.ROOT_PASSWORD)
        .add(DatabaseEngineModel.IMAGE)
        .add(DatabaseEngineModel.MEMORY_LIMIT_MB)
        .add(DatabaseEngineModel.CPU_LIMIT)
        // Not columns: the server's own settings, used from its next restart (EngineConnections).
        .add(DatabaseContainerKind.CONNECTION_LIMIT)
        .showWhen(DatabaseContainerKind.CONNECTION_LIMIT.getName(), DatabaseEngineModel.ENGINE.getName(),
            DatabaseModel.ENGINE_POSTGRES, DatabaseModel.ENGINE_MYSQL)
        .add(DatabaseContainerKind.CACHE_MB)
        .showWhen(DatabaseContainerKind.CACHE_MB.getName(), DatabaseEngineModel.ENGINE.getName(),
            DatabaseModel.ENGINE_POSTGRES)
        // See InstanceParts: a host is enrolled deliberately, never inline.
        .add(RelationPick.of(DatabaseEngineModel.HOST_ID, HostModel.MODEL_ID).creatable(false).build())
        .add(DatabaseEngineModel.STATUS)
        .add(DatabaseEngineModel.FAILURE_REASON)
        // An engine is a kind, a host and its superuser. The image override and the ceilings have defaults.
        .section(FormSection.advanced(
            DatabaseEngineModel.IMAGE.getName(),
            DatabaseEngineModel.MEMORY_LIMIT_MB.getName(),
            DatabaseEngineModel.CPU_LIMIT.getName(),
            DatabaseContainerKind.CONNECTION_LIMIT.getName(), DatabaseContainerKind.CACHE_MB.getName()))
        .build();

    /**
     * Destroys a managed database: its container and volume (dedicated) or its logical database and user (shared).
     * Demands {@code destroy} on the record; offered dead while a live workload still holds its credentials.
     */
    public static final Operation<Row, Void, Integer> DELETE = Operation.declare(HohenheimIds.id("delete_database"))
        .happened(OperationSentences.of("delete_database"))
        .label(CmsMicrocopy.of("delete"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_database_description"))
        .icon(Icon.TRASH)
        .one(DATABASE)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .facts(OperationFact.DESTRUCTIVE)
        .result(Integer.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Moves a dedicated database onto its host's shared engine, in the background. */
    public static final Operation<Row, Void, Void> MOVE_TO_SHARED =
        Operation.declare(HohenheimIds.id("move_database_shared"))
            .happened(OperationSentences.of("move_database_shared"))
            .label(HohenheimMicrocopy.DATABASE.of("move_shared"))
            .description(HohenheimMicrocopy.DATABASE.of("move_shared_hint"))
            .icon(Icon.of("layer-group"))
            .one(DATABASE)
            .verb(HohenheimVerbs.MOVE_TO_SHARED)
            .gate(HohenheimSources.OPERATOR)
            .command(CmsCommands.EXTERNAL)
            .register();

    /**
     * Removes the old copy a move of the database left: the one its stamp names (its read names it), else the
     * dedicated engine a move onto a shared engine left held; applies only while one is, and the database itself stays
     * (DatabaseWrites.finishOldEngine).
     */
    public static final Operation<Row, Void, Void> FINISH_OLD_ENGINE =
        Operation.declare(HohenheimIds.id("finish_database_old_engine"))
            .happened(OperationSentences.of("finish_database_old_engine"))
            .label(HohenheimMicrocopy.DATABASE.of("finish_old_engine"))
            .description(HohenheimMicrocopy.DATABASE.of("finish_old_engine_hint"))
            .icon(Icon.of("broom"))
            .one(DATABASE)
            .verb(HohenheimVerbs.FINISH_OLD_ENGINE)
            .gate(HohenheimSources.OPERATOR)
            .command(CmsCommands.EXTERNAL)
            .register();

    /**
     * Dumps the database to the backup target beside its nightly dumps, now, as a background run whose code the
     * answer names and whose progress the panel shows; offered dead on a temporary database, on one that is not
     * running and while no backup target is set. Answers the dump's id.
     */
    public static final Operation<Row, Void, Integer> BACK_UP_NOW =
        Operation.declare(HohenheimIds.id("back_up_database"))
            .happened(OperationSentences.of("back_up_database"))
            .label(HohenheimMicrocopy.DATABASE.of("back_up_now"))
            .description(HohenheimMicrocopy.DATABASE.of("back_up_now_hint"))
            .icon(Icon.of("box-archive"))
            .one(DATABASE)
            .verb(HohenheimVerbs.BACK_UP)
            .gate(HohenheimSources.OPERATOR)
            .result(Integer.class)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(OperationSteps.of(
                OperationSteps.step("back_up", HohenheimMicrocopy.DATABASE.of("back_up_now_step"))))
            .register();

    /** The recorded escape hatch once a normal destroy failed: the record goes, the host may keep orphans. */
    public static final Operation<Row, Void, Void> FORCE_DELETE =
        Operation.declare(HohenheimIds.id("force_delete_database"))
            .happened(OperationSentences.of("force_delete_database"))
            .label(HohenheimMicrocopy.DATABASE.of("force_delete"))
            .description(HohenheimMicrocopy.DATABASE.of("force_delete_hint"))
            .icon(Icon.of("triangle-exclamation"))
            .one(DATABASE)
            .verb(HohenheimVerbs.FORCE_DELETE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Destroys an engine: its container and the volume every database sat on; offered dead while one still does. */
    public static final Operation<Row, Void, Integer> DELETE_ENGINE =
        Operation.declare(HohenheimIds.id("delete_database_engine"))
            .happened(OperationSentences.of("delete_database_engine"))
            .label(CmsMicrocopy.of("delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_database_engine_description"))
            .icon(Icon.TRASH)
            .one(ENGINE)
            .verb(OperationVerb.DELETE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .result(Integer.class)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** The engine's recorded escape hatch once a normal destroy failed. */
    public static final Operation<Row, Void, Void> FORCE_DELETE_ENGINE =
        Operation.declare(HohenheimIds.id("force_delete_database_engine"))
            .happened(OperationSentences.of("force_delete_database_engine"))
            .label(HohenheimMicrocopy.DATABASE_ENGINE.of("force_delete"))
            .description(HohenheimMicrocopy.DATABASE_ENGINE.of("force_delete_hint"))
            .icon(Icon.of("triangle-exclamation"))
            .one(ENGINE)
            .verb(HohenheimVerbs.FORCE_DELETE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /**
     * Moves the engine a database server runs on off its Docker named volume onto its Hohenheim folder: the volume move
     * of that engine (ContainerVolumeMoves), named by the server its reader knows; applicable while it has not moved.
     */
    public static final Operation<Row, Void, InstanceOperations.VolumesMoved> MOVE_ENGINE_VOLUMES =
        Operation.declare(HohenheimIds.id("move_database_engine_volumes"))
            .happened(OperationSentences.of("move_database_engine_volumes"))
            .label(HohenheimMicrocopy.INSTANCE.of("move_volumes"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("move_database_engine_volumes_description"))
            .icon(Icon.of("folder-tree"))
            .one(ENGINE)
            .verb(HohenheimVerbs.MOVE_VOLUMES)
            .gate(HohenheimSources.OPERATOR)
            .result(InstanceOperations.VolumesMoved.class)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** {@link #MOVE_ENGINE_VOLUMES} for the engine a dedicated database runs on. */
    public static final Operation<Row, Void, InstanceOperations.VolumesMoved> MOVE_DATABASE_VOLUMES =
        Operation.declare(HohenheimIds.id("move_database_volumes"))
            .happened(OperationSentences.of("move_database_volumes"))
            .label(HohenheimMicrocopy.INSTANCE.of("move_volumes"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("move_database_volumes_description"))
            .icon(Icon.of("folder-tree"))
            .one(DATABASE)
            .verb(HohenheimVerbs.MOVE_VOLUMES)
            .gate(HohenheimSources.OPERATOR)
            .result(InstanceOperations.VolumesMoved.class)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** The password change's one input: blank generates a password, as a create does. */
    public static final StringField NEW_PASSWORD = StringField.builder(DatabaseModel.DB_PASSWORD.getInputName())
        .secret()
        .label(HohenheimMicrocopy.DATABASE.of("new_password"))
        .help(HohenheimMicrocopy.DATABASE.of("new_password_help")
            .withArg("minimum", ManagedDatabase.Engine.LOGICAL_PASSWORD_MIN)
            .withArg("maximum", ManagedDatabase.Engine.LOGICAL_IDENTIFIER_MAX))
        .build();

    /** @param password the password to set, null to generate one */
    public record PasswordInput(@Nullable Secret password) {
    }

    /**
     * Sets a new password inside the engine serving the database (a shared database's user, a dedicated engine's own
     * credential), then stores it (DatabaseWrites.changePassword); demands {@code manage} on the record, which an
     * operator holds on every one. Attached workloads get it at their next deploy or restart: an application's page
     * asks for that deploy (the stored row is part of its release fingerprint), any other workload's for a restart
     * (its attachment's deployed credential generation falls behind the database's).
     *
     * AIDEV-NOTE: synchronous, not a background run: the engine work is ONE exec of a credential script, as bounded as
     * the logical drop a delete runs inline. It spends hh_db_io, the budget of the verbs that exec inside a managed
     * database's engine.
     */
    public static final Operation<Row, PasswordInput, Void> CHANGE_PASSWORD =
        Operation.declare(HohenheimIds.id("change_database_password"))
            .happened(OperationSentences.of("change_database_password"))
            .label(HohenheimMicrocopy.DATABASE.of("change_password"))
            .description(HohenheimMicrocopy.DATABASE.of("change_password_hint"))
            .icon(Icon.of("key"))
            .one(DATABASE)
            // An assistant sets a password through database_set's change (DatabaseRecordWrites), which asks this
            // operation's gate and availability before the same writer stores it; nothing answers it back.
            .notForAssistants("its password goes in through database_set, which asks this operation's gate and"
                + " availability; no tool places it on its own")
            .gate(OperationGate.open().subjectCapability(HohenheimCapabilities.MANAGE))
            .input(OperationInput.of(FormSpec.builder().add(NEW_PASSWORD).build(), PasswordInput.class,
                    values -> new PasswordInput(values.get(NEW_PASSWORD.getName()) instanceof Secret typed
                        ? typed : null))
                .component(NEW_PASSWORD.getName(), "password"))
            .rateLimit(HohenheimEndpoints.DATABASE_IO_LIMIT)
            .command(CmsCommands.EXTERNAL)
            .register();

    static {
        OperationHandlers.attach(DELETE)
            .authorize((database, input, access) -> mayDestroy(database, access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "destroying a database demands destroy on it"))
            .availability(Availability.batch((databases, access) -> DeleteImpact.databasesInUse(databases)))
            .handle(call -> {
                DatabaseWrites.destroy(call.subject());
                return 1;
            });
        OperationHandlers.attach(BACK_UP_NOW)
            .availability(Availability.batch((databases, access) -> backUpUnavailable(databases)))
            .handle(call -> {
                Row dump = DatabaseBackups.backUpNow(call.subject());
                // The dump it made, by its code and size: one way to name a record in every tool's answer.
                call.reportStepDone(HohenheimMicrocopy.DATABASE.of("back_up_now_done")
                    .withArg("name", TenantDatabases.shownName(call.subject()))
                    .withArg("dump", RecordCodes.nameUnjudged(DatabaseDumpModel.MODEL_ID,
                        String.valueOf((Object) dump.get(DatabaseDumpModel.ID))))
                    .withArg("size", Objects.requireNonNullElse(dump.get(DatabaseDumpModel.SIZE_BYTES), 0L)));
                return dump.get(DatabaseDumpModel.ID);
            });
        OperationHandlers.attach(MOVE_TO_SHARED)
            // Its hosts, their shared engines and the records on them read once for the page.
            .applies(Applicability.batch((databases, access, source) -> DatabaseService.moveRefusals(databases)
                .stream().map(Objects::isNull).toList()))
            .availability(Availability.batch((databases, access) -> moveUnavailable(databases)))
            .handle(call -> {
                new DatabaseService().moveToSharedEngineInBackground(call.subject().get(DatabaseModel.NAME));
                return null;
            });
        OperationHandlers.attach(FINISH_OLD_ENGINE)
            // The leftovers of the page's databases read once.
            .applies(Applicability.batch((databases, access, source) -> oldCopiesLeft(databases)))
            .handle(call -> {
                DatabaseWrites.finishOldEngine(call.subject());
                return null;
            });
        OperationHandlers.attach(FORCE_DELETE)
            .applies(database -> DatabaseModel.STATUS_DESTROY_FAILED.equals(database.get(DatabaseModel.STATUS)))
            .handle(call -> {
                DatabaseWrites.forceDestroy(call.subject());
                return null;
            });
        OperationHandlers.attach(DELETE_ENGINE)
            .availability(Availability.batch((engines, access) -> DeleteImpact.enginesInUse(engines)))
            .handle(call -> {
                DatabaseWrites.destroyEngine(call.subject());
                return 1;
            });
        OperationHandlers.attach(FORCE_DELETE_ENGINE)
            .applies(engine -> DatabaseModel.STATUS_DESTROY_FAILED.equals(engine.get(DatabaseEngineModel.STATUS)))
            .handle(call -> {
                DatabaseWrites.forceDestroyEngine(call.subject());
                return null;
            });
        OperationHandlers.attach(MOVE_ENGINE_VOLUMES)
            .applies(engine -> ContainerVolumeMoves.ownedUnmoved(DatabaseEngineModel.MODEL_ID,
                engine.get(DatabaseEngineModel.ID)))
            .handle(call -> new ContainerVolumeMoves().moveOwned(DatabaseEngineModel.MODEL_ID,
                call.subject().get(DatabaseEngineModel.ID)));
        OperationHandlers.attach(MOVE_DATABASE_VOLUMES)
            .applies(database -> ContainerVolumeMoves.ownedUnmoved(DatabaseModel.MODEL_ID,
                database.get(DatabaseModel.ID)))
            .handle(call -> new ContainerVolumeMoves().moveOwned(DatabaseModel.MODEL_ID,
                call.subject().get(DatabaseModel.ID)));
        // A database server's read says it moves first, and how, while its engine keeps a named volume (to whoever may
        // move it), and its folder: where it is mounted, its use and how its files are written (R9). Its status is the
        // one verdict of what it does (R14 U2: it read "active" while its engine was down); a dedicated database's
        // read says the same of its own engine (R14 P3).
        RecordReadLines.register(DatabaseEngineModel.MODEL_ID, DatabaseParts.class,
            Set.of(DatabaseEngineModel.STATUS.getName()), DatabaseParts::serverReadLines);
        RecordReadLines.register(DatabaseModel.MODEL_ID, DatabaseParts.class, Set.of(DatabaseModel.STATUS.getName()),
            DatabaseParts::databaseReadLines);
        OperationHandlers.attach(CHANGE_PASSWORD)
            .availability(Availability.batch((databases, access) -> passwordUnavailable(databases)))
            .handle(call -> {
                DatabaseWrites.changePassword(call.subject(),
                    Objects.requireNonNull(call.input(), "the password change has its input").password());
                return null;
            });
    }

    /**
     * What a read of database servers says of each one's own data: that it moves first while its engine keeps a named
     * volume, then its engine's folders, each said as an app's read says it without the folder's code, which names a
     * record of the engine its reader does not read.
     *
     * @return per server key it says something of, its lines
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> serverReadLines(@NonNull Collection<String> keys,
                                                                                   @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        boolean movable = MOVE_ENGINE_VOLUMES.gate().admits(access);
        List<Row> servers = Models.get(DatabaseEngineModel.class).find()
            .where(DatabaseEngineModel.ID.in(idsOf(keys))).all();
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofEngines(servers);
        for (Row server : servers) {
            int id = server.get(DatabaseEngineModel.ID);
            String key = String.valueOf(id);
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(statusLine(verdicts.apply(server), access));
            Row engine = OwnedInstances.soleOwnedBy(DatabaseEngineModel.MODEL_ID, id);
            if (engine == null) {
                lines.put(key, said);
                continue;
            }
            Microcopy move = movable ? ContainerVolumeMoves.toMove(DatabaseEngineModel.MODEL_ID, id) : null;
            if (move != null) said.add(new RecordReadLines.Line(InstanceOperationHandlers.MUST_MOVE,
                access.text(move)));
            said.addAll(engineLines(engine, access));
            said.addAll(DatabaseServerConnections.lines(server, access));
            // Whether the dumps of each of its databases share drives with its data, to an operator: the storage on
            // this machine is theirs (AreaStorages, the derivation an app's read says).
            if (HohenheimAccess.isAdmin(access)) {
                for (Row database : DatabaseEngines.databasesOn(id)) {
                    Microcopy beside = AreaStorages.besideDumps(database);
                    if (beside != null) {
                        said.add(new RecordReadLines.Line(InstanceOperationHandlers.BESIDE_DATA, access.text(
                            HohenheimMicrocopy.INSTANCE.of("backup_beside_of")
                                .withArg("name", String.valueOf((Object) database.get(DatabaseModel.NAME)))
                                .withArg("beside", beside))));
                    }
                }
            }
            lines.put(key, said);
        }
        return lines;
    }

    /**
     * What a read of databases says of each one's status, the one verdict of what it does, and, while its own engine
     * keeps a named volume, that it moves first and how (to whoever may move it); a dedicated database's own folders
     * are said as a server's are (R17 P4: its read had no volume line).
     *
     * @return per database key, its lines
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> databaseReadLines(
            @NonNull Collection<String> keys, @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        boolean movable = MOVE_DATABASE_VOLUMES.gate().admits(access);
        List<Row> databases = Models.get(DatabaseModel.class).find()
            .where(DatabaseModel.ID.in(idsOf(keys))).all();
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
        // Where each one's backups stand, as its Last backup cell says it: one read of each for them all.
        Map<Integer, DatabaseBackups.Stored> newest = DatabaseBackups.newestOf(idsOf(databases));
        Map<Integer, Row> attempts = DatabaseBackups.latestAttemptOf(idsOf(databases));
        // Each dedicated database's own engine as its server resolves it, read once for the page (a database in a move
        // with its app owns one engine on each server).
        Map<Integer, Row> serving = DatabaseInstances.ownedAmong(databases);
        // Where each one is reached on networks of one's own (the engine serving it is the member), to an operator,
        // whose surfaces networks are: read once for them all.
        Map<Integer, List<OwnNetworks.Place>> places = !HohenheimAccess.isAdmin(access) ? Map.of()
            : OwnNetworks.placesOf(serving.values().stream().map(engine -> (Integer) engine.get(InstanceModel.ID))
                .toList());
        // When the nightly dump runs next, the schedules read once for them all.
        Function<Instant, @Nullable Instant> nextRuns = BackupDatabases.nextRuns();
        Instant now = Now.instant();
        // The old copies moves left and could not remove, to an operator, whose call removes them: read once.
        Map<Integer, Microcopy> leftCopies = HohenheimAccess.isAdmin(access) ? DatabaseServerMoves.leftCopies(databases)
            : Map.of();
        for (Row database : databases) {
            int id = database.get(DatabaseModel.ID);
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(statusLine(verdicts.apply(database), access));
            said.add(backupLine(backupOf(database, newest.get(id), attempts.get(id)), database, access));
            if (!Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
                said.add(new RecordReadLines.Line(NIGHTLY_DUMP_LINE,
                    access.text(nightlyDumpWords(nextRuns.apply(now), newest.get(id)))));
            }
            Microcopy signsIn = DatabaseEnvInjection.signsInAt(database);
            if (signsIn != null) said.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.DATABASE_OVERVIEW
                .of("signs_in")), access.text(signsIn)));
            Microcopy move = movable ? ContainerVolumeMoves.toMove(DatabaseModel.MODEL_ID, id) : null;
            if (move != null) said.add(new RecordReadLines.Line(InstanceOperationHandlers.MUST_MOVE,
                access.text(move)));
            Row servingEngine = serving.get(id);
            if (servingEngine != null) {
                for (OwnNetworks.Place place : places.getOrDefault((Integer) servingEngine.get(InstanceModel.ID),
                        List.of())) {
                    said.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK
                        .of("net_read_network").withArg("network", place.network())),
                        access.text(DatabaseOverview.reachedOn(database, place))));
                }
            }
            Microcopy left = HohenheimAccess.isAdmin(access) ? DatabaseOverview.leftWords(database) : null;
            if (left != null) {
                said.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.OWN_NETWORK.of("net_read_left")),
                    access.text(left)));
            }
            Microcopy copyLeft = leftCopies.get(id);
            if (copyLeft != null) {
                said.add(new RecordReadLines.Line(access.text(HohenheimMicrocopy.DATABASE_OVERVIEW
                    .of("database_move_left")), access.text(copyLeft)));
            }
            Row engine = DatabaseModel.isShared(database) ? null : servingEngine;
            if (engine != null) said.addAll(engineLines(engine, access));
            // Whether its dumps share drives with its data, to an operator (AreaStorages, as an app's read says it).
            Microcopy beside = HohenheimAccess.isAdmin(access) ? AreaStorages.besideDumps(database) : null;
            if (beside != null) {
                said.add(new RecordReadLines.Line(InstanceOperationHandlers.BESIDE_DATA, access.text(beside)));
            }
            lines.put(String.valueOf(id), said);
        }
        return lines;
    }

    /**
     * @return an engine's memory warning where its cap is below what its kind books for its shape, then its folders,
     *         each said as an app's read says it without the folder's code
     */
    private static @NonNull List<RecordReadLines.Line> engineLines(@NonNull Row engine,
                                                                  @NonNull AccessContext access) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(engine);
        Row host = Models.get(HostModel.class).findById(HostModel.canonicalHostId(engine.get(InstanceModel.HOST_ID)));
        List<RecordReadLines.Line> lines = new ArrayList<>();
        // (R18B N2) The kind's footprint for this shape is its measured startup peak (ManagedDatabase.Engine): a cap
        // an operator set below it is said, never refused, as a measured peak may prove a cap too small but the
        // footprint was chosen with headroom (a shared engine's is "headroom, not need").
        if (handler != null) {
            long cap = InstanceCapacity.maximumMbOf(engine);
            int need = handler.defaultFootprintMb(InstanceModel.settingsOf(engine));
            if (cap > 0 && cap < need) {
                lines.add(new RecordReadLines.Line(MEMORY_LINE, access.text(HohenheimMicrocopy.DATABASE
                    .of("memory_below_engine_need").withArg("cap", ByteUnit.MEGABYTE.bytes(cap))
                    .withArg("need", ByteUnit.MEGABYTE.bytes(need)))));
            }
        }
        for (Row volume : InstanceVolumes.declaredFor(engine.get(InstanceModel.ID))) {
            lines.add(InstanceVolumes.readLine(volume, null, handler != null && handler.volumesOverwrittenInPlace(),
                host, access));
        }
        return lines;
    }

    /** The name of a database's or a database server's memory warning line in a read. */
    public static final String MEMORY_LINE = "memory";

    /** @return a read's status line: what the verdict says the record does, and why where it does not serve */
    private static RecordReadLines.@NonNull Line statusLine(@NonNull DatabaseVerdict verdict,
                                                          @NonNull AccessContext access) {
        String state = access.text(verdict.state().label());
        return new RecordReadLines.Line(STATUS_LINE, verdict.reason() == null ? state
            : state + ": " + access.text(verdict.reason()));
    }

    /** The name of a database's or a database server's status line in a read. */
    public static final String STATUS_LINE = "status";

    /** @return the record ids among a read's keys, a key that is no id left out */
    private static @NonNull List<Integer> idsOf(@NonNull Collection<String> keys) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    private DatabaseParts() {
    }

    // -- the operator's databases ---------------------------------------------------------------------------------

    /**
     * Docker-provisioned managed databases. Every field describing the provisioned engine is frozen once it exists,
     * except the resource ceilings, which the update applies by recreating the container onto the same data volume.
     *
     * AIDEV-NOTE: the update was absent until 2026-08-30, and the gap was not cosmetic: the caps are booked against
     * the host's memory budget at CREATE, so a database sized wrong could only be lived with or DELETED. The database
     * capability vocabulary still declares no {@code config} verb (see
     * {@code HohenheimAccess.declareGrantableModels}): the tenant funnel admits no write to a stored database row,
     * so this is an OPERATOR resize, which the /manage twin does not offer.
     */
    public static @NonNull PanelResource<Row> admin() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            // The state as a glyph before the name with its problem under it, else the name with where it runs under
            // it; the engine, what uses it and its last backup.
            // The name inside the engine, the host, the placement and its engine move behind the picker and the
            // filters; the overview and the Restore tab carry them.
            .column(ResourceHealth.columnWithHiddenHeader())
            .column(ColumnSpec.fromField(DatabaseModel.NAME).filterable().subtext(RUNS_ON_COLUMN).build())
            .column(ColumnSpec.virtual(RUNS_ON_COLUMN, HohenheimMicrocopy.DATABASE_LIST.of("runs_on_column")).hidden()
                .build())
            .column(ColumnSpec.fromField(DatabaseModel.ENGINE).filterable().build())
            // The project a database is made for, a fact of its own beside the name its project gave it.
            .column(ColumnSpec.virtual(PROJECT_COLUMN, HohenheimMicrocopy.HOHENHEIM_FIELD.of("project"))
                .renderer(CmsTemplateIds.CELL_RECORD_LINKS).build())
            .column(ColumnSpec.virtual(USED_BY_COLUMN, HohenheimMicrocopy.DATABASE_LIST.of("used_by_column"))
                .renderer(CmsTemplateIds.CELL_RECORD_LINKS).build())
            .column(lastBackupColumn().build())
            .column(ColumnSpec.fromField(DatabaseModel.DB_NAME).filterable().copyable().hidden().build())
            .column(ColumnSpec.fromField(DatabaseModel.HOST_ID)
                .relation(RelationPick.of(DatabaseModel.HOST_ID, HostModel.MODEL_ID).build()).hidden().build())
            .column(ColumnSpec.fromField(DatabaseModel.PLACEMENT).filterable().hidden().build())
            .column(ColumnSpec.fromField(DatabaseModel.ENGINE_ID)
                .relation(RelationPick.of(DatabaseModel.ENGINE_ID, DatabaseEngineModel.MODEL_ID).build())
                .hidden().build())
            .column(ColumnSpec.fromField(DatabaseModel.EPHEMERAL).filterable().hidden().build())
            .column(ColumnSpec.fromField(DatabaseModel.STATUS).filterable().hidden().build())
            .filter(FilterSpec.leaf(DatabaseModel.NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(DatabaseModel.NAME)).build())
            .filter(FilterSpec.leaf(DatabaseModel.ENGINE, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(DatabaseModel.ENGINE)).build())
            .filter(FilterSpec.leaf(DatabaseModel.DB_NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(DatabaseModel.DB_NAME)).build())
            .filter(FilterSpec.leaf(DatabaseModel.PLACEMENT, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(DatabaseModel.PLACEMENT)).build())
            .filter(FilterSpec.leaf(DatabaseModel.EPHEMERAL, CoreTypes.IS_TRUE, CoreTypes.IS_FALSE)
                .label(FieldLabels.labelFor(DatabaseModel.EPHEMERAL)).build())
            .filter(FilterSpec.leaf(DatabaseModel.STATUS, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(DatabaseModel.STATUS)).build())
            .build();
        return entry(HohenheimIds.id("database"), Set.of())
            // The database's state, read for a page at once: the list's glyph and the overview's first band.
            .health(ResourceHealth.batch((databases, access) -> {
                Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
                return database -> verdicts.apply(database).health();
            }))
            // One of the admin sidebar's eight rows; the /manage twin keeps its group. Its database servers stand
            // under it, linked from its toolbar (board FO135 Database-Servers).
            .navGroup(NavGroup.DEFAULT)
            .navOrder(30)
            .relatedPages(RelatedPage.toPeer(HohenheimSlugs.DATABASE_ENGINES))
            .list(ResourceList.rows(table).chrome(CmsSupport.WIDE_LIST).facets().ruleFilters()
                // The managed name and the name inside the engine are different strings; a connection string only
                // ever carries the second.
                .search(DatabaseModel.NAME, DatabaseModel.DB_NAME)
                .widgets(scope -> AttentionCollector.band(DashboardAttention.band(AttentionCollector.databases())))
                .computed(Objects.requireNonNull(table.column(RUNS_ON_COLUMN)),
                    (database, request) -> runsOnCell(database, request))
                .computed(Objects.requireNonNull(table.column(USED_BY_COLUMN)),
                    (database, request) -> usedByCell(database, request))
                .computed(Objects.requireNonNull(table.column(LAST_BACKUP_COLUMN)),
                    (database, request) -> lastBackupCell(database, backupOf(database), request.conduit()))
                .rowLinkToTab(RecordOverview.SLUG)
                // The selected database's Overview beside the list (the board's 2fr / 1fr): its connection, users
                // and backups, under the Overview tab's own gate.
                .previewBeside(RecordOverview.SLUG)
                // The shared engines the listed records live on, under the list.
                .widgetsBelow(DatabaseParts::enginesCard)
                // Every linked server's databases beside this one's, as each keeps them.
                .held(HELD_DATABASES)
                .build())
            .form(ResourceForm.<Row>of(ADMIN_FORM)
                .placedCreates(ClusterLists.PLACED)
                .landingTab(RecordOverview.SLUG)
                .tabLabel(HohenheimMicrocopy.APP_OVERVIEW.of("configuration"))
                .bindings(adminBindings())
                .createDefaults((access, panel) -> DatabaseParts.createDefaults(access))
                .notice((database, access) -> resizeNotice(database))
                .build())
            .writes(ResourceMutations.rows()
                .create(call -> DatabaseCreateChoices.createAsOperator(call.access(), call.values()))
                .update(call -> {
                    DatabaseWrites.change(Objects.requireNonNull(call.record()), call.values(), call.merged());
                    return null;
                })
                .delete(DELETE)
                .build())
            .deleteConfirmation(deleteConfirmation())
            .actions(Stream.concat(Stream.of(backUpNow(), backupLink(HohenheimIds.id("backup_database"), false),
                changePassword(), moveToShared(), finishOldEngine(),
                forceDelete(FORCE_DELETE, HohenheimMicrocopy.DATABASE, PageShownNames::ofDatabase)),
                DatabasePower.databaseActions().stream()).toList())
            // The overview first (the record's front door), then the restore tab; no history, as the legacy subpages()
            // override had it; contributed tabs (zenit-auth's Access tab) join like on every converted entry.
            .tabs(ResourceTabs.<Row>of(List.of(DatabaseOverview.tab(), DatabaseDumpParts.tab(),
                new DatabaseRestorePage())).withContributions())
            .build();
    }

    /**
     * The /manage twin: the databases the caller may view, allocated through the tenant funnel, backed up by a holder
     * of {@code backups}, its credentials on their own capability's tab; no edit, move or force delete. At a project's
     * address it is the project's Databases (board FO135 Databases), its New database offered as far as the project
     * allows ({@link DatabaseCreateChoices}) and not at all where it allows none.
     */
    public static @NonNull PanelResource<Row> manage() {
        FormSpec form = DatabaseCreateChoices.form(NEW_TITLE);
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(DatabaseModel.NAME).build())
            .column(ColumnSpec.fromField(DatabaseModel.ENGINE).build())
            .column(ColumnSpec.virtual(USED_BY_COLUMN, HohenheimMicrocopy.DATABASE_LIST.of("used_by_column"))
                .renderer(CmsTemplateIds.CELL_RECORD_LINKS).build())
            .column(ColumnSpec.fromField(DatabaseModel.DB_NAME).copyable().hidden().build())
            // The placement TOKEN and nothing else: a tenant may see that their database shares a server (it
            // explains why no ceilings are theirs to set), never which server it is -- a server's name is another
            // tenant's neighbour list.
            .column(ColumnSpec.fromField(DatabaseModel.PLACEMENT).hidden().build())
            .column(stateColumn())
            .column(ColumnSpec.fromField(DatabaseModel.STATUS).filterable().hidden().build())
            // An app's Backups tab reads it here too (InstanceBackupsPage), so this list holds it behind its picker.
            .column(lastBackupColumn().hidden().build())
            .build();
        // A row of the tenant's sidebar, in its place (ManagePanel's sidebar note), and its list page, behind ONE gate
        // (listOpens, S3.6): what the sidebar does not offer never opens by its address. reachesAny, because an id set
        // cannot express every-record authority.
        return ManageTwin.gated(entry(ManageTwin.id("database"), Set.of(DatabaseRecordWrites.USED_BY.getName(),
                    DatabaseRecordWrites.PROJECT.getName(), DatabaseRecordWrites.DATABASE_SERVER.getName())),
                TenantScopes.DATABASES,
                ResourceTabs.<Row>of(List.of(new ManageDatabaseCredentialsPage())),
                DatabaseParts::listOpens)
            .navGroup(NavGroup.DEFAULT)
            .navOrder(30)
            .shownAtDoors()
            // The host and the engine on it are operator inventory: never a rule, sort, search or value of this list.
            .withholds(HostFields.of(DatabaseModel.MODEL_ID))
            // Download backup, its one inline action, stays a button on a phone's card (ListChrome.rowActionKept).
            .list(ResourceList.rows(table).chrome(CmsSupport.WIDE_LIST.withRowActionKept(true)).facets().ruleFilters()
                .search(DatabaseModel.NAME, DatabaseModel.DB_NAME)
                .computed(Objects.requireNonNull(table.column(STATE_COLUMN)),
                    (database, request) -> DatabaseVerdict.ofDatabase(database).cell())
                .computed(Objects.requireNonNull(table.column(USED_BY_COLUMN)),
                    (database, request) -> usedByCell(database, request))
                .computed(Objects.requireNonNull(table.column(LAST_BACKUP_COLUMN)),
                    (database, request) -> lastBackupCell(database, backupOf(database), request.conduit()))
                .build())
            // One primary submit, at the foot (board FO135 New-Database): no second Create database in the heading.
            .form(ResourceForm.<Row>of(form)
                .bindings(DatabaseCreateChoices.bindings())
                .createDefaults((access, panel) -> DatabaseCreateChoices.defaults(form, access))
                .createLabel(CREATE_TITLE)
                .savesAtFootOnly()
                .build())
            // THE tenant allocation funnel, in one call: the namespaced name, the credentials, the placement, the
            // creator's manage grant and the quota charge. Hidden AND enforced without the type-level allocation
            // permission or, at a project's address, a role that may create there in a project allowing databases;
            // the funnel asks it again, because the API and any later caller reach it, not this.
            .authority(ResourceAuthority.<Row>builder().createRefusing(null, TenantDatabases::createRefusal).build())
            .writes(ResourceMutations.rows()
                .create(call -> DatabaseCreateChoices.create(call.access(), call.values()))
                .delete(DELETE)
                .build())
            .deleteConfirmation(deleteConfirmation())
            .actions(List.of(backupLink(ManageTwin.id("backup_database"), true), changePassword()))
            .build();
    }

    /**
     * THE gate of the tenant's Databases row and list: where its reader may make one; at a project's address where he
     * may make none, only for a reader who creates nothing there yet holds Backups over its databases (a Helper with
     * that right: Download backup is the list's alone), his others being on Home (board FO135 Home-No-Databases,
     * onHome); elsewhere while he sees any.
     */
    static boolean listOpens(@NonNull AccessContext access) {
        if (TenantDatabases.canAllocate(access)) {
            return true;
        }
        if (!onHome(access)) {
            return HohenheimAccess.reachesAny(access, DatabaseModel.MODEL_ID, HohenheimCapabilities.VIEW);
        }
        Integer door = Objects.requireNonNull(Projects.doorProjectId(access), "onHome stands at a project's address");
        Row project = Models.get(ProjectModel.class).findById(door);
        return project != null && !Projects.mayCreateInto(access, project)
            && HohenheimAccess.reachesAny(access, DatabaseModel.MODEL_ID, HohenheimCapabilities.BACKUPS);
    }

    /**
     * @return whether, at a project's address, its databases are on Home rather than a sidebar row of their own: where
     *         its reader may make none (board FO135 Home-No-Databases; Home where he may, board Home, lists none)
     */
    static boolean onHome(@NonNull AccessContext access) {
        return Projects.doorProjectId(access) != null && !TenantDatabases.canAllocate(access);
    }

    /**
     * Home's Databases card at a project's address where its reader may make none: each database he may see, its kind
     * and the apps using it, opening its page. Nothing elsewhere, or while he sees none.
     */
    static @NonNull WidgetTree homeCard(@NonNull ListScope scope) {
        AccessContext access = scope.accessContext();
        if (!onHome(access)) {
            return WidgetTree.empty();
        }
        Conduit conduit = access.conduit();
        String panelSlug = CmsSupport.panelSlug(conduit);
        Panel panel = PanelRegistry.getBySlug(panelSlug);
        List<Row> databases = panel == null ? List.of() : AppDirectory.listed(panel, HohenheimSlugs.DATABASES, access);
        if (databases.isEmpty()) {
            return WidgetTree.empty();
        }
        // Each database a row named by the name it was given, a link of its own in the link colour, its kind and the
        // apps using it as one run of facts under it (board FO135 Home-No-Databases draws them as columns of a register).
        List<WidgetItem> items = new ArrayList<>();
        List<@Nullable String> names = TenantDatabases.shownNames(databases);
        for (int i = 0; i < databases.size(); i++) {
            Row database = databases.get(i);
            String kind = CmsSupport.enumValueLabel(DatabaseModel.ENGINE,
                String.valueOf((Object) database.get(DatabaseModel.ENGINE))).asString(conduit);
            String apps = DeleteImpact.workloadsHolding(database.get(DatabaseModel.ID));
            // Used by is said even when nothing uses it yet, as the Databases list says it ("No app").
            items.add(new WidgetItem(String.valueOf(names.get(i)),
                CmsRoutes.open(panelSlug, HohenheimSlugs.DATABASES, database.get(DatabaseModel.ID)).toUrl(),
                List.of()).withFacts(List.of(kind, apps.isEmpty()
                    ? HohenheimMicrocopy.DATABASE_OVERVIEW.of("used_by_none").asString(conduit) : apps)));
        }
        WidgetInstance card = CardWidget.of(HohenheimMicrocopy.DATABASE.of("plural"),
            new WidgetTree(List.of(ItemListWidget.withTitleLinks(items, null))));
        return new WidgetTree(List.of(AdminDashboard.section(card)));
    }

    /**
     * The identity, nav placement and plain row reads both database twins share.
     *
     * @param asked the twin's form entries no column holds, which a stored database answers with nothing
     */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id, @NonNull Set<String> asked) {
        return PanelResource.builder(id, HohenheimSlugs.DATABASES, DATABASE)
            .label(HohenheimMicrocopy.DATABASE.of("plural"))
            .recordLabel(HohenheimMicrocopy.DATABASE.of("singular"))
            .description(HohenheimMicrocopy.DATABASE.of("nav_hint"))
            .icon(Icon.of("database"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(50)
            .reads(ResourceReads.rows().pageBatch((databases, access) -> {
                // The state cell, the last backup, the name and the project of a page of databases, judged together
                // (their computed cells are the one-record reads): one read of the newest dumps and one of the
                // projects for the page.
                Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
                Map<Integer, DatabaseBackups.Stored> newest = DatabaseBackups.newestOf(idsOf(databases));
                Map<Integer, Row> attempts = DatabaseBackups.latestAttemptOf(idsOf(databases));
                Map<String, Row> projects = Projects.projectsOf(DatabaseModel.MODEL_ID, idsOf(databases));
                Predicate<Row> said = projectsSaid(access);
                return (database, column) -> {
                    Row project = projects.get(String.valueOf((Object) database.get(DatabaseModel.ID)));
                    if (column.name().equals(DatabaseModel.NAME.getName())) {
                        return TenantDatabases.shownName(database, project);
                    }
                    return switch (column.name()) {
                        case STATE_COLUMN -> verdicts.apply(database).cell();
                        case LAST_BACKUP_COLUMN -> lastBackupCell(database, backupOf(database,
                            newest.get(database.get(DatabaseModel.ID)), attempts.get(database.get(DatabaseModel.ID))),
                            access.conduit());
                        case PROJECT_COLUMN -> projectCell(project != null && said.test(project) ? project : null,
                            access);
                        default -> null;
                    };
                };
            }).mapValues(asked, (database, values) -> {
                // The name it is shown by, as its title and list say it; the stored one stays the connection's.
                Map<String, Object> mapped = new LinkedHashMap<>(values);
                if (mapped.containsKey(DatabaseModel.NAME.getName())) {
                    mapped.put(DatabaseModel.NAME.getName(), TenantDatabases.shownName(database));
                }
                if (mapped.containsKey(DatabaseModel.IMAGE.getName())) {
                    // The image it RUNS: a shared database's is its server's, whatever its own column says.
                    mapped.put(DatabaseModel.IMAGE.getName(), EngineHost.runningImage(database));
                }
                worded(mapped, DatabaseModel.FAILURE_REASON);
                for (String entry : asked) mapped.put(entry, null);
                return mapped;
            }));
    }

    /** Puts a stored failure reason in its reader's words ({@link HohenheimViolations#storedMessage}), not as stored. */
    private static void worded(@NonNull Map<String, Object> values, @NonNull Field<String, ?> failureReason) {
        if (values.get(failureReason.getName()) instanceof String stored && !stored.isBlank()) {
            values.put(failureReason.getName(), HohenheimViolations.storedMessage(stored));
        }
    }

    /**
     * The project a database is made for, by name, opening the project; "No project" for the operator's own and for
     * one the reader is not told of ({@link #projectsSaid}).
     */
    private static @NonNull RecordLinksCell projectCell(@Nullable Row project, @NonNull AccessContext access) {
        if (project == null) {
            return RecordLinksCell.none(HohenheimMicrocopy.DATABASE_LIST.of("project_none"));
        }
        Integer id = project.get(ProjectModel.ID);
        return RecordLinksCell.of(new RecordLink(String.valueOf((Object) project.get(ProjectModel.NAME)),
            CmsRoutes.open(CmsSupport.panelSlug(access.conduit()), HohenheimSlugs.PROJECTS, id).toUrl()));
    }

    /**
     * @return which projects a surface tells the reader a database is made for, as a fact of its own, read once: none
     *         at a project's own address, where it is implied, else the projects the reader sees (Projects.visibleTo)
     */
    static @NonNull Predicate<Row> projectsSaid(@NonNull AccessContext access) {
        if (Projects.doorProjectId(access) != null) {
            return project -> false;
        }
        if (HohenheimAccess.isAdmin(access)) {
            return project -> true;
        }
        Set<Object> visible = new HashSet<>();
        for (Row project : Projects.visibleTo(access)) visible.add(project.get(ProjectModel.ID));
        return project -> visible.contains(project.get(ProjectModel.ID));
    }

    /**
     * What a list or read of databases tells the caller beside each one's name, each fact under the argument that sets
     * it: the project it is made for (as {@link #saysProject} allows) and the apps that use it, each by code and name,
     * as far as the caller may name them.
     *
     * @return per database key it says something of, those lines
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                     @NonNull AccessContext access) {
        Map<String, Row> projects = Projects.projectsOf(DatabaseModel.MODEL_ID, keys);
        Predicate<Row> told = projectsSaid(access);
        Set<String> toldIds = new LinkedHashSet<>();
        projects.forEach((key, project) -> {
            if (told.test(project)) toldIds.add(String.valueOf((Object) project.get(ProjectModel.ID)));
        });
        Map<String, String> projectNames = toldIds.isEmpty() ? Map.of()
            : RecordCodeOperations.referencedNames(ProjectModel.MODEL_ID, toldIds, access);
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        Map<Integer, List<Row>> apps = InstanceDatabaseLinks.liveInstancesAmong(ids);
        Set<String> appIds = new LinkedHashSet<>();
        apps.values().forEach(rows -> rows.forEach(app -> appIds.add(String.valueOf((Object) app.get(
            InstanceModel.ID)))));
        Map<String, String> appNames = appIds.isEmpty() ? Map.of()
            : RecordCodeOperations.referencedNames(InstanceModel.MODEL_ID, appIds, access);
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        for (String key : keys) {
            List<RecordReadLines.Line> said = new ArrayList<>();
            Row project = projects.get(key);
            String named = project == null ? null : projectNames.get(String.valueOf((Object) project.get(
                ProjectModel.ID)));
            if (named != null) said.add(new RecordReadLines.Line(DatabaseRecordWrites.PROJECT.getName(), named));
            List<String> using = new ArrayList<>();
            Integer id = RawValues.parsedInt(key);
            for (Row user : id == null ? List.<Row>of() : apps.getOrDefault(id, List.of())) {
                String app = appNames.get(String.valueOf((Object) user.get(InstanceModel.ID)));
                if (app != null) using.add(app);
            }
            if (!using.isEmpty()) {
                said.add(new RecordReadLines.Line(DatabaseRecordWrites.USED_BY.getName(), String.join(", ", using)));
            }
            if (!said.isEmpty()) lines.put(key, said);
        }
        return lines;
    }

    private static @NonNull List<Integer> idsOf(@NonNull List<? extends Row> databases) {
        List<Integer> ids = new ArrayList<>(databases.size());
        for (Row database : databases) {
            ids.add(database.get(DatabaseModel.ID));
        }
        return ids;
    }

    /**
     * A record describes a provisioned container, so its every field is frozen once that container exists -- except
     * the resource ceilings, the one thing an operator can legitimately get wrong at create.
     */
    private static @NonNull List<ResourceFieldBinding> adminBindings() {
        // STATUS is service-owned: read on a record, never asked on a create.
        return List.of(
            ResourceFieldBinding.storedState(DatabaseModel.STATUS.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.NAME.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.ENGINE.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.DB_NAME.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.DB_USER.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.DB_PASSWORD.getInputName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.IMAGE.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.EPHEMERAL.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.HOST_ID.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.PLACEMENT.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseModel.ENGINE_ID.getName()),
            // A shared record has no ceilings of its own: the container is the ENGINE's and is booked once, at the
            // engine's cap. Hiding them is the honest shape; the form notice names where they live.
            hiddenWhenShared(DatabaseModel.MEMORY_LIMIT_MB),
            hiddenWhenShared(DatabaseModel.CPU_LIMIT),
            // The reason is shown ONLY on a record that carries one.
            ProvisionedRecords.failureReasonWhenSet(DatabaseModel.FAILURE_REASON));
    }

    /** Editable on the CREATE form, hidden once the record turns out to be shared. */
    private static @NonNull ResourceFieldBinding hiddenWhenShared(@NonNull Field<?, ?> field) {
        return ResourceFieldBinding.of(field.getName(),
            FieldAccess.customRecordAware((ctx, record) ->
                record instanceof Row row && DatabaseModel.isShared(row)
                    ? FieldAccess.Decision.HIDDEN : FieldAccess.Decision.EDITABLE)
                .readableWhere(ctx -> DatabaseModel.PLACEMENT.ne(DatabaseModel.PLACEMENT_SHARED)));
    }

    /**
     * The placement defaults to the shared tier; the host is left to the create, which places a database on the host
     * of the server it names or lands on (TenantDatabases.hostOn), else a project's as placement chooses and the
     * operator's own on this machine.
     *
     * AIDEV-NOTE: shared is a DEFAULT, not a resolution. An engine that cannot host logical databases (Redis) and a
     * tmpfs database are dedicated by definition, and leaving the select on shared for one of those is refused BY NAME
     * ({@code database_placement_unsupported} / {@code database_ephemeral_shared}) rather than silently rewritten.
     * Until 2026-11-29 the host defaulted to this machine, so a database for a project whose default server lives on
     * another host was refused as on the wrong host. That default was never what made this machine's host row: the
     * boot's seed does (LocalHostSeeder), and a blank host resolves to it (HostModel.canonicalHostId).
     */
    private static @NonNull Map<String, Object> createDefaults(@NonNull AccessContext access) {
        Map<String, Object> values = new LinkedHashMap<>(ADMIN_FORM.defaultValues());
        values.put(DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED);
        return values;
    }

    /**
     * What the fields cannot say: a new ceiling RECREATES the engine container, so open connections drop while it
     * comes back -- or, for a shared record, that its ceilings are the engine's. Only on a stored record.
     */
    private static @Nullable Microcopy resizeNotice(@NonNull Row database) {
        if (database.get(DatabaseModel.ID) == null) {
            return null;
        }
        return DatabaseModel.isShared(database)
            ? HohenheimMicrocopy.DATABASE.of("shared_notice")
            : HohenheimMicrocopy.DATABASE.of("resize_notice");
    }

    /** An operator holds {@code destroy} on every record; a delegate on the records it was granted it on. */
    static boolean mayDestroy(@NonNull Row database, @NonNull AccessContext access) {
        return HohenheimAccess.hasDatabaseCapability(access, database.get(DatabaseModel.ID),
                HohenheimCapabilities.DESTROY);
    }

    /**
     * What deleting THIS record actually takes with it, which the two placements do not share: a dedicated record's
     * container and data volume go, a shared record's logical database and user are dropped inside an engine that
     * stays up serving everybody else.
     */
    private static @NonNull DeleteConfirmation<Row> deleteConfirmation() {
        return DeleteConfirmation.<Row>of(DeleteConfirmation.body(
                HohenheimMicrocopy.DATABASE.of("delete_confirm")))
            .forRow((database, request) -> DeleteConfirmation.body(HohenheimMicrocopy.DATABASE.of(
                    DatabaseModel.isShared(database) ? "delete_confirm_shared" : "delete_confirm")
                .withArg("name", String.valueOf(PageShownNames.ofDatabase(database)))));
    }

    /**
     * The backup download.
     *
     * @param delegated whether it is the /manage twin's, shown only to a holder of {@code backups} (reachesRecord,
     *                  never the fresh walk: this runs once per rendered row, and the download keeps the walk)
     */
    private static @NonNull PanelAction<Row> backupLink(@NonNull Identifier id, boolean delegated) {
        PanelAction.LinkBuilder<Row> link = PanelAction.<Row>link(id, ActionPlacement.ROW)
            .label(HohenheimMicrocopy.DATABASE.of("backup"))
            .icon(Icon.of("download"))
            .route((database, request) -> HohenheimEndpoints.DATABASES_BACKUP
                .with(HohenheimEndpoints.DATABASE_NAME, database.get(DatabaseModel.NAME)));
        if (delegated) {
            link.shownWhen((database, access) -> HohenheimAccess.reachesRecord(access, DatabaseModel.MODEL_ID,
                database.get(DatabaseModel.ID), HohenheimCapabilities.BACKUPS));
        }
        return link.build();
    }

    /**
     * Offered only where the move can succeed: a dedicated, active record whose engine has logical databases at all.
     *
     * AIDEV-NOTE: not DESTRUCTIVE: the move keeps the dump AND the old data volume as two rollbacks, and painting it
     * red beside a real delete devalues the red. Not PRIMARY either, and in the heading's More menu: a placement change
     * done once in a database's life never leads its page; Back up now leads by position.
     */
    private static @NonNull PanelAction<Row> moveToShared() {
        return PanelAction.<Row, Void>places(MOVE_TO_SHARED, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.DATABASE.of("move_started")
                    .withArg("name", PageShownNames.ofDatabase(request.subject()))))
            .inlineInRow(false)
            .inlineOnRecord(false)
            // The record-less fallback the framework requires beside a dynamic one.
            .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.DATABASE.of("move_shared"),
                HohenheimMicrocopy.DATABASE.of("move_shared_ok"),
                HohenheimMicrocopy.DATABASE.of("move_shared_confirm_generic"), ActionStyle.PRIMARY))
            .dynamicConfirmation(database -> ConfirmationSpec.of(HohenheimMicrocopy.DATABASE.of("move_shared"),
                HohenheimMicrocopy.DATABASE.of("move_shared_ok"),
                HohenheimMicrocopy.DATABASE.of("move_shared_confirm")
                    .withArg("name", PageShownNames.ofDatabase(database)),
                ActionStyle.PRIMARY))
            .build();
    }

    /**
     * @return per database, in order, whether a move left an old copy its finish removes: one its stamp names past
     *         its window, or a dedicated engine held after a move onto a shared engine
     */
    private static @NonNull List<Boolean> oldCopiesLeft(@NonNull List<? extends Row> databases) {
        List<Boolean> held = DatabaseInstances.holdOldEngines(databases);
        Set<Integer> stamped = DatabaseServerMoves.leftBehindAmong(databases);
        List<Boolean> left = new ArrayList<>(held.size());
        for (int i = 0; i < held.size(); i++) {
            left.add(held.get(i) || stamped.contains((Integer) databases.get(i).get(DatabaseModel.ID)));
        }
        return left;
    }

    /** "Finish removing the old engine", in the More menus only: it applies once in a database's life, if ever. */
    private static @NonNull PanelAction<Row> finishOldEngine() {
        return PanelAction.<Row, Void>places(FINISH_OLD_ENGINE, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.DATABASE.of("finish_old_engine_done")
                        .withArg("name", PageShownNames.ofDatabase(request.subject()))))
            .inlineInRow(false)
            .inlineOnRecord(false)
            .build();
    }

    /**
     * The recorded escape hatch of a database or an engine, visible ONLY once a normal destroy already failed and
     * typed-confirmed with the record's own name; the container and volume may survive on the host, where the
     * reconciler reports them as orphans.
     *
     * @param scope the record kind's copy: {@code force_delete}, {@code force_delete_confirm_generic},
     *              {@code force_delete_confirm} and {@code force_delete_done}
     * @param named the name the record is shown by, which its typed confirmation asks
     */
    private static @NonNull PanelAction<Row> forceDelete(@NonNull Operation<Row, Void, Void> operation,
                                                         @NonNull HohenheimMicrocopy scope,
                                                         @NonNull Function<Row, @Nullable String> named) {
        ConfirmationSpec force = ConfirmationSpec.verb(scope.of("force_delete"),
            scope.of("force_delete_confirm_generic"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Void>places(operation, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(scope.of("force_delete_done")
                    .withArg("name", named.apply(request.subject()))))
            .style(ActionStyle.DESTRUCTIVE)
            .inlineInRow(false)
            .confirmation(force)
            .dynamicConfirmation(row -> force.withBody(scope.of("force_delete_confirm")
                .withArg("name", named.apply(row))).withTypedConfirmation(String.valueOf(named.apply(row))))
            .build();
    }

    /**
     * "Back up now" in the row and the record heading: a run whose progress the panel follows; the dump lands in the
     * Backups card.
     */
    private static @NonNull PanelAction<Row> backUpNow() {
        return PanelAction.<Row, Integer>placesRun(BACK_UP_NOW, ActionPlacement.ROW).build();
    }

    /**
     * "Change password" in the More menus, asking for a password or none (generated); the answer names what happens to
     * the apps using it, never the value, which the connection card shows behind its reveal.
     */
    private static @NonNull PanelAction<Row> changePassword() {
        ConfirmationSpec confirm = ConfirmationSpec.verb(HohenheimMicrocopy.DATABASE.of("change_password"),
            HohenheimMicrocopy.DATABASE.of("change_password_confirm_generic"), ActionStyle.DEFAULT);
        return PanelAction.<Row, Void>places(CHANGE_PASSWORD, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.DATABASE.of("password_changed")
                    .withArg("name", PageShownNames.ofDatabase(request.subject()))))
            .inlineInRow(false)
            .inlineOnRecord(false)
            .confirmation(confirm)
            .dynamicConfirmation(database -> confirm.withBody(HohenheimMicrocopy.DATABASE.of("change_password_confirm")
                .withArg("name", PageShownNames.ofDatabase(database))))
            .build();
    }

    /** @return per database: why its password cannot be changed now (not serving), null where it can */
    static @NonNull List<@Nullable Microcopy> passwordUnavailable(@NonNull List<? extends Row> databases) {
        return whileNotServing(databases, HohenheimMicrocopy.DATABASE.of("password_not_active"),
            HohenheimMicrocopy.DATABASE.of("password_not_serving"));
    }

    /** @return why this database cannot be backed up now, or null when it can */
    static @Nullable Microcopy backUpUnavailable(@NonNull Row database) {
        return backUpUnavailable(List.of(database)).get(0);
    }

    /**
     * @return per database: why it cannot be backed up now, null where it can; the verdicts read once for all. A
     *         temporary one never is; an engine that does not serve says so first, then a missing backup target.
     */
    static @NonNull List<@Nullable Microcopy> backUpUnavailable(@NonNull List<? extends Row> databases) {
        List<Row> persistent = new ArrayList<>();
        for (Row database : databases) {
            if (!Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
                persistent.add(database);
            }
        }
        Microcopy noTarget = persistent.isEmpty() ? null : DatabaseBackups.defaultTargetRefusal();
        // The storages the databases chose for themselves, read once for the page.
        Set<Integer> chosen = new HashSet<>();
        for (Row database : persistent) {
            Integer own = database.get(DatabaseModel.BACKUP_TARGET_ID);
            if (own != null) {
                chosen.add(own);
            }
        }
        Set<Integer> existing = new HashSet<>();
        if (!chosen.isEmpty()) {
            for (Row storage : Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.in(chosen))
                    .all()) {
                existing.add(storage.get(BackupTargetModel.ID));
            }
        }
        // A dump runs inside the engine serving it.
        Iterator<Microcopy> notServing = whileNotServing(persistent,
            HohenheimMicrocopy.DATABASE.of("back_up_not_active"),
            HohenheimMicrocopy.DATABASE.of("back_up_not_serving")).iterator();
        List<Microcopy> reasons = new ArrayList<>(databases.size());
        for (Row database : databases) {
            if (Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
                reasons.add(HohenheimMicrocopy.DATABASE.of("back_up_temporary"));
            } else {
                Microcopy engine = notServing.next();
                Integer own = database.get(DatabaseModel.BACKUP_TARGET_ID);
                Microcopy target = own == null ? noTarget : existing.contains(own) ? null
                    : HohenheimMicrocopy.DATABASE.of("back_up_own_target_missing");
                reasons.add(engine != null ? engine : target);
            }
        }
        return reasons;
    }

    /** @return why this database cannot move onto a shared engine now (the move dumps it from the engine it leaves) */
    public static @Nullable Microcopy moveUnavailable(@NonNull Row database) {
        return moveUnavailable(List.of(database)).get(0);
    }

    /** @return per database: why it cannot move onto a shared engine now, null where it can */
    static @NonNull List<@Nullable Microcopy> moveUnavailable(@NonNull List<? extends Row> databases) {
        return whileNotServing(databases, HohenheimMicrocopy.DATABASE.of("move_not_active"),
            HohenheimMicrocopy.DATABASE.of("move_not_serving"));
    }

    /**
     * Why a verb that runs inside each database's engine (a dump, a move) cannot run now: the verdict every surface
     * reads, never the stored "active", judged for all the databases at once.
     *
     * @param plain      the verb's words for a verdict that gives no reason
     * @param withReason the verb's words around the verdict's reason
     * @return per database those words, null while it serves
     */
    private static @NonNull List<@Nullable Microcopy> whileNotServing(@NonNull List<? extends Row> databases,
                                                                    @NonNull Microcopy plain,
                                                                    @NonNull Microcopy withReason) {
        List<Microcopy> reasons = new ArrayList<>(databases.size());
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
        for (Row database : databases) {
            DatabaseVerdict verdict = verdicts.apply(database);
            reasons.add(verdict.serves() ? null
                : verdict.reason() == null ? plain : withReason.withArg("reason", verdict.asSentence()));
        }
        return reasons;
    }

    /** @return what a database with no dump yet is told: why it cannot be backed up now, or how it will be */
    static @NonNull Microcopy neverBackedUpDetail(@NonNull Row database) {
        Microcopy unavailable = backUpUnavailable(database);
        return unavailable != null ? unavailable : HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_never_detail");
    }

    /**
     * The muted line under a database's name: its shared server, or a server of its own; its host is a column. The
     * servers' names are read once for the page, never once per row.
     */
    private static @NonNull String runsOnCell(@NonNull Row database, @NonNull PanelRequest request) {
        Conduit conduit = request.conduit();
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        String engine = conduit.memo(ENGINE_NAMES, () -> {
            Map<Integer, String> names = new HashMap<>();
            for (Row row : Models.get(DatabaseEngineModel.class).find().all()) {
                names.put(row.get(DatabaseEngineModel.ID), String.valueOf((Object) row.get(DatabaseEngineModel.NAME)));
            }
            return names;
        }).getOrDefault(engineId, "#" + engineId);
        return DatabaseOverview.listedOn(database, engine).asString(conduit);
    }

    /**
     * The apps using a database, by name, each linked to its overview (the overview's Used by card's link) for a
     * reader who may open it; "No app" when none does.
     */
    private static @NonNull RecordLinksCell usedByCell(@NonNull Row database, @NonNull PanelRequest request) {
        List<Row> instances = DeleteImpact.liveInstancesOf(database.get(DatabaseModel.ID));
        if (instances.isEmpty()) {
            return RecordLinksCell.none(HohenheimMicrocopy.DATABASE_OVERVIEW.of("used_by_none"));
        }
        boolean listed = AppDirectory.offers(request.panel(), HohenheimSlugs.INSTANCES, request.access());
        List<RecordLink> links = new ArrayList<>();
        for (Row instance : instances) {
            boolean opens = listed && HohenheimAccess.reachesRecord(request.access(), InstanceModel.MODEL_ID,
                instance.get(InstanceModel.ID), HohenheimCapabilities.VIEW);
            links.add(new RecordLink(String.valueOf((Object) instance.get(InstanceModel.NAME)),
                opens ? InstanceParts.recordRoute(request.panelSlug(), instance, null).toUrl() : null));
        }
        return RecordLinksCell.of(links);
    }

    /**
     * The Database servers card under the list: every database server of the servers the list keeps (this one's and,
     * for a viewer shown them, those of the servers it manages, as each told them) by its name, its kind on its host,
     * how many databases it holds and its state, this server's opening it. Nothing while none is kept.
     */
    private static @NonNull WidgetTree enginesCard(@NonNull ListScope scope) {
        Conduit conduit = scope.accessContext().conduit();
        List<WidgetFact> facts = new ArrayList<>();
        if (scope.keepsServer(LinkedServers.ownName())) {
            List<Row> engines = Models.get(DatabaseEngineModel.class).find()
                .orderBy(DatabaseEngineModel.ID, SortOrder.ASC).all();
            String panelSlug = CmsSupport.panelSlug(conduit);
            Map<Integer, Long> counts = engines.isEmpty() ? Map.of() : countDatabasesPerEngine();
            Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofEngines(engines);
            for (Row engine : engines) {
                Integer id = engine.get(DatabaseEngineModel.ID);
                // Several of one kind on one host are told apart by their names (board FO135 Database servers).
                facts.add(WidgetFact.link(String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)),
                    engineHolds(engine, HostModel.canonicalNameOf(engine.get(DatabaseEngineModel.HOST_ID)),
                        counts.getOrDefault(id, 0L), verdicts.apply(engine).state().label()).asString(conduit),
                    CmsRoutes.open(panelSlug, HohenheimSlugs.DATABASE_ENGINES, id).toUrl()));
            }
        }
        if (ClusterLists.shows(scope.accessContext())) {
            for (KeptRow engine : ClusterLists.rows(Models.get(DatabaseEngineModel.class), DatabaseEngineStates.KIND)) {
                HeldRecords.Holder server = ClusterLists.holderOf(engine);
                StateLineCell state = ClusterLists.toldState(engine);
                if (server == null || !scope.keepsServer(server.name()) || !engine.readable() || state == null) {
                    continue;
                }
                KeptRow host = ClusterLists.byKey(Models.get(HostModel.class), HostModel.MODEL_ID)
                    .get(ClusterLists.sibling(engine, engine.get(DatabaseEngineModel.HOST_ID)));
                List<KeptRow> on = ClusterLists.grouped(Models.get(DatabaseModel.class), DatabaseModel.MODEL_ID,
                    DatabaseModel.ENGINE_ID.getName()).get(ClusterLists.sibling(engine,
                    engine.get(DatabaseEngineModel.ID)));
                Microcopy holds = engineHolds(engine, host != null ? host.title()
                    : "#" + engine.get(DatabaseEngineModel.HOST_ID), on == null ? 0L : on.size(),
                    state.label() != null ? state.label() : Objects.requireNonNull(state.note(), "a state line"));
                // A linked server's opens nothing here yet; its server is named, as its rows in the list name it.
                facts.add(WidgetFact.of(engine.title(), HohenheimMicrocopy.DATABASE_LIST.of("engine_holds_on")
                    .withArg("holds", holds).withArg("server", server.name()).asString(conduit)));
            }
        }
        if (facts.isEmpty()) {
            return WidgetTree.empty();
        }
        // Its lead is the Database servers list's own description: one wording for both.
        WidgetInstance card = new WidgetInstance(CardWidget.ID,
            Map.of("title", HohenheimMicrocopy.DATABASE_LIST.of("engines_title"), "lead",
                CmsSupport.navHint(HohenheimMicrocopy.DATABASE_ENGINE)),
            new WidgetTree(List.of(FactListWidget.of(facts))));
        return new WidgetTree(List.of(AdminDashboard.section(card)));
    }

    /** @return what a database server holds, in words: its kind on its host, its databases counted, its state */
    private static @NonNull Microcopy engineHolds(@NonNull Row engine, @NonNull String host, long databases,
                                                  @NonNull Microcopy state) {
        return HohenheimMicrocopy.DATABASE_LIST.of("engine_holds")
            .withArg("engine", CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE,
                String.valueOf((Object) engine.get(DatabaseEngineModel.ENGINE)))).withArg("host", host)
            .withArg("databases", HohenheimCounts.of("databases", databases))
            .withArg("state", Labels.inSentence(state));
    }

    /**
     * Where a database's backups stand: the Last backup cell and the dashboard's Backups tile read one verdict.
     *
     * AIDEV-NOTE: a {@link StateBadge}, not a worded state: an overdue or recent dump's badge reads the dump's age.
     */
    enum BackupState implements StateBadge {

        /** A temporary database is never backed up, by design. */
        TEMPORARY("temporary", BadgeVariant.OUTLINE),

        /** A persistent database with no stored dump. */
        NEVER("never", BadgeVariant.WARNING),

        /** The newest dump is older than the nightly backup allows ({@link #BACKUP_OVERDUE_AFTER}). */
        OVERDUE("overdue", BadgeVariant.WARNING),

        /** The newest dump is recent. */
        DONE("done", BadgeVariant.SUCCESS),

        /** The newest attempt failed: its reason, beside when the last one that succeeded was taken. */
        FAILED("failed", BadgeVariant.DESTRUCTIVE);

        private final String token;
        private final BadgeVariant variant;

        BackupState(@NonNull String token, @NonNull BadgeVariant variant) {
            this.token = token;
            this.variant = variant;
        }

        @Override
        public @NonNull String token() {
            return this.token;
        }

        @Override
        public @NonNull BadgeVariant variant() {
            return this.variant;
        }

        /** @return whether the database is meant to have backups at all, so a count of backed-up things holds it */
        boolean expectsBackups() {
            return switch (this) {
                case TEMPORARY -> false;
                case NEVER, OVERDUE, DONE, FAILED -> true;
            };
        }
    }

    /**
     * @param state  where its backups stand
     * @param newest its newest stored dump, null when it has none or is temporary
     * @param failed its newest attempt when that one failed, null otherwise
     */
    record BackupReading(@NonNull BackupState state, DatabaseBackups.@Nullable Stored newest, @Nullable Row failed) {}

    /** @return where this database's backups stand, read from its dumps ({@link DatabaseBackups}) */
    static @NonNull BackupReading backupOf(@NonNull Row database) {
        if (Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            return backupOf(database, null, null);
        }
        Integer id = database.get(DatabaseModel.ID);
        return backupOf(database, DatabaseBackups.newest(id),
            id == null ? null : DatabaseBackups.latestAttemptOf(List.of(id)).get(id));
    }

    /** @param newest its newest complete dump, read by the caller (for a page at once); its attempts unread */
    static @NonNull BackupReading backupOf(@NonNull Row database, DatabaseBackups.@Nullable Stored newest) {
        return backupOf(database, newest, null);
    }

    /**
     * @param newest  its newest complete dump, read by the caller (for a page at once)
     * @param attempt its newest attempt of any outcome, read by the caller; null when it has none or none was read
     */
    static @NonNull BackupReading backupOf(@NonNull Row database, DatabaseBackups.@Nullable Stored newest,
                                           @Nullable Row attempt) {
        if (Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            return new BackupReading(BackupState.TEMPORARY, null, null);
        }
        if (attempt != null && BackupStatus.FAILED.key().equals(attempt.get(DatabaseDumpModel.STATUS))) {
            return new BackupReading(BackupState.FAILED, newest, attempt);
        }
        if (newest == null) {
            return new BackupReading(BackupState.NEVER, null, null);
        }
        return new BackupReading(newest.at().isBefore(Now.instant().minus(BACKUP_OVERDUE_AFTER))
            ? BackupState.OVERDUE : BackupState.DONE, newest, null);
    }

    /**
     * The newest stored dump as a word and a line: how long ago and how big, a warning when it is older than the
     * nightly backup allows, "Never" as a warning while a persistent database has none (with no line beside the row's
     * own Back up now, unless that verb cannot run), "Not backed up" for a temporary one, and a newest attempt that
     * failed with its reason and when the last one that succeeded was taken.
     */
    private static @NonNull StateLineCell lastBackupCell(@NonNull Row database, @NonNull BackupReading backup,
                                                         @NonNull Conduit conduit) {
        return backupCell(backup, () -> backUpUnavailable(database), conduit);
    }

    /**
     * {@link #lastBackupCell} of a reading whose words for a database without a backup come from {@code unavailable}:
     * this server's judgement of its own database, or what a linked server told of its own.
     */
    private static @NonNull StateLineCell backupCell(@NonNull BackupReading backup,
                                                     @NonNull Supplier<@Nullable Microcopy> unavailable,
                                                     @NonNull Conduit conduit) {
        BackupWords words = backupWords(backup, unavailable, conduit, WithheldFailure.showsDetail(conduit));
        return StateLineCell.of(backup.state(), words.word(), words.line());
    }

    /**
     * Where a database's backups stand, as its Last backup cell and its read say it.
     *
     * @param word what the badge says
     * @param line the line beside it, null for none
     */
    private record BackupWords(@NonNull Microcopy word, @Nullable Microcopy line) {}

    /**
     * @return the words of a reading ({@link #lastBackupCell}), the one source of both the cell and the read
     * @param operator whether the reader reads a failure's real cause rather than the tenant's safe words
     */
    private static @NonNull BackupWords backupWords(@NonNull BackupReading backup,
                                                    @NonNull Supplier<@Nullable Microcopy> unavailable,
                                                    @NonNull Conduit conduit, boolean operator) {
        DatabaseBackups.Stored newest = backup.newest();
        return switch (backup.state()) {
            case TEMPORARY -> new BackupWords(HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_temporary"),
                HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_temporary_detail"));
            case NEVER -> new BackupWords(HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_never"), unavailable.get());
            case OVERDUE -> new BackupWords(Microcopy.literal(ago(Objects.requireNonNull(newest), conduit)),
                HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_overdue_detail").withArg("size", newest.bytes()));
            case DONE -> new BackupWords(Microcopy.literal(ago(Objects.requireNonNull(newest), conduit)),
                UsageData.sizeOf(newest.bytes()));
            case FAILED -> new BackupWords(HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_last_failed"),
                failedLine(Objects.requireNonNull(backup.failed()), newest, operator));
        };
    }

    /**
     * @return when the newest attempt failed and why, then when the last one that succeeded was taken, if any; the
     *         operator reads the real cause, a tenant the safe words
     */
    private static @NonNull Microcopy failedLine(@NonNull Row failed, DatabaseBackups.@Nullable Stored newest,
                                                 boolean operator) {
        Microcopy reason = operator ? DatabaseBackups.causeOf(failed) : DatabaseBackups.failureOf(failed);
        Instant at = failed.get(DatabaseDumpModel.UPDATED_AT);
        if (at == null) {
            at = failed.get(DatabaseDumpModel.CREATED_AT);
        }
        return newest == null
            ? HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_last_failed_never").withArg("at", at)
                .withArg("reason", reason)
            : HohenheimMicrocopy.DATABASE_OVERVIEW.of("backup_last_failed_detail").withArg("at", at)
                .withArg("reason", reason).withArg("good", newest.at());
    }

    /** @return a read's backup line: its Last backup cell's words */
    private static RecordReadLines.@NonNull Line backupLine(@NonNull BackupReading backup, @NonNull Row database,
                                                          @NonNull AccessContext access) {
        // A read judges its reader by the access it carries: an operator off the tenant panel reads the cause.
        boolean operator = !CmsSupport.isDelegatedPanel(access.conduit()) && HohenheimAccess.isAdmin(access);
        BackupWords words = backupWords(backup, () -> backUpUnavailable(database), access.conduit(), operator);
        return new RecordReadLines.Line(BACKUP_LINE, words.line() == null ? access.text(words.word())
            : access.text(words.word()) + ": " + access.text(words.line()));
    }

    /** The name of a database's backup line in a read. */
    public static final String BACKUP_LINE = "backup";

    /** The name of a database's read line saying when its nightly dump runs next and when the last one was taken. */
    public static final String NIGHTLY_DUMP_LINE = "nightly_dump";

    /**
     * @param next when the nightly backup runs next, null when that is not known
     * @param last its newest complete dump, null for none
     * @return when a database's nightly dump runs next and when its last complete one was taken, in words
     */
    static @NonNull Microcopy nightlyDumpWords(@Nullable Instant next, DatabaseBackups.@Nullable Stored last) {
        return nightlyWords(next, last == null ? null : last.at());
    }

    /** @return when a nightly backup comes next, null for not known, and when the last complete one was made */
    static @NonNull Microcopy nightlyWords(@Nullable Instant next, @Nullable Instant last) {
        return HohenheimMicrocopy.DATABASE_OVERVIEW.of("nightly_dump_value")
            .withArg("next", next == null ? HohenheimMicrocopy.DATABASE_OVERVIEW.of("nightly_dump_next_unknown")
                : HohenheimMicrocopy.DATABASE_OVERVIEW.of("nightly_dump_at").withArg("at", next))
            .withArg("last", last == null ? HohenheimMicrocopy.DATABASE_OVERVIEW.of("nightly_dump_last_none")
                : HohenheimMicrocopy.DATABASE_OVERVIEW.of("nightly_dump_at").withArg("at", last));
    }

    private static @NonNull String ago(DatabaseBackups.@NonNull Stored dump, @NonNull Conduit conduit) {
        return Wording.relative(conduit.getReader(), dump.at(), conduit.getMessageResolver());
    }

    /** The state column every database and engine list draws in place of the stored status. */
    private static @NonNull ColumnSpec stateColumn() {
        return ColumnSpec.virtual(STATE_COLUMN, HohenheimMicrocopy.DATABASE_LIST.of("state_column"))
            .renderer(HohenheimTemplateIds.CELL_STATE_LINE).build();
    }

    /** The last-backup column of both database lists, which an app's Backups tab reads its databases' cells through. */
    private static ColumnSpec.@NonNull Builder lastBackupColumn() {
        return ColumnSpec.virtual(LAST_BACKUP_COLUMN, HohenheimMicrocopy.DATABASE_LIST.of("last_backup_column"))
            .renderer(HohenheimTemplateIds.CELL_STATE_LINE);
    }

    // -- the shared engines ---------------------------------------------------------------------------------------

    /**
     * The SHARED database engines: engine processes serving many managed databases as logical databases, any number
     * of every kind and version per host, told apart by name, kind, image and host. Create provisions in the
     * background, the two ceilings are the only editable columns afterwards (a recreate, exactly like a dedicated
     * database's resize), and the delete is offered dead while a record lives on it.
     *
     * AIDEV-NOTE: an engine deliberately survives its last database. Recreating one costs a minute and a port, and a
     * host booking that flaps with the last delete is worse than an idle engine process (docs/shared-database-engines).
     */
    public static @NonNull PanelResource<Row> engines() {
        TableSpec<Row> table = TableSpec.<Row>builder()
            // The kind under the name in plain words, as the board draws it: never a pill that breaks mid-word.
            .column(ColumnSpec.fromField(DatabaseEngineModel.NAME).filterable().subtext(KIND_TEXT_COLUMN).build())
            .column(ColumnSpec.virtual(KIND_TEXT_COLUMN, HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind")).hidden()
                .build())
            .column(ColumnSpec.fromField(DatabaseEngineModel.ENGINE).filterable().hidden().build())
            .column(ColumnSpec.fromField(DatabaseEngineModel.HOST_ID)
                .relation(RelationPick.of(DatabaseEngineModel.HOST_ID, HostModel.MODEL_ID).build())
                .build())
            .column(ColumnSpec.virtual(RUNNING_IMAGE_COLUMN, FieldLabels.labelFor(DatabaseEngineModel.IMAGE)).build())
            .column(ColumnSpec.virtual(WHO_COLUMN, HohenheimMicrocopy.DATABASE_ENGINE.of("who_may_use")).build())
            .column(stateColumn())
            .column(ColumnSpec.virtual(DATABASES_COLUMN,
                HohenheimMicrocopy.DATABASE_ENGINE.of("databases")).build())
            .column(ColumnSpec.fromField(DatabaseEngineModel.MEMORY_LIMIT_MB).build())
            .column(ColumnSpec.fromField(DatabaseEngineModel.STATUS).filterable().hidden().build())
            .filter(FilterSpec.leaf(DatabaseEngineModel.NAME, CoreTypes.CONTAINS)
                .label(FieldLabels.labelFor(DatabaseEngineModel.NAME)).build())
            .filter(FilterSpec.leaf(DatabaseEngineModel.ENGINE, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(DatabaseEngineModel.ENGINE)).build())
            .filter(FilterSpec.leaf(DatabaseEngineModel.STATUS, CoreTypes.EQUALS)
                .label(FieldLabels.labelFor(DatabaseEngineModel.STATUS)).build())
            .build();
        return PanelResource.builder(HohenheimIds.id("database_engine"), HohenheimSlugs.DATABASE_ENGINES, ENGINE)
            .label(HohenheimMicrocopy.DATABASE_ENGINE.of("plural"))
            .recordLabel(HohenheimMicrocopy.DATABASE_ENGINE.of("singular"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.DATABASE_ENGINE))
            .icon(Icon.of("server"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(51)
            // Beside Databases, never under Settings (board FO135 Database-Servers: "Databases / Database servers"):
            // its pages mark Databases in the rail, reached from the Databases list's servers card.
            .showInNav(false)
            .standsUnder(HohenheimSlugs.DATABASES)
            // The state cell of a page of engines, judged together (its computed cell is the one-record read).
            .reads(ResourceReads.rows().pageBatch((engines, access) -> {
                Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofEngines(engines);
                return (engine, column) -> STATE_COLUMN.equals(column.name()) ? verdicts.apply(engine).cell() : null;
            }).mapValues(Set.of(DatabaseRecordWrites.ONLY_FOR.getName(),
                    DatabaseContainerKind.CONNECTION_LIMIT.getName(), DatabaseContainerKind.CACHE_MB.getName()),
                    (engine, values) -> {
                Map<String, Object> mapped = new LinkedHashMap<>(values);
                Row owner = ProjectAllowances.ownersOf(List.of(engine)).get(engine.get(DatabaseEngineModel.ID));
                mapped.put(DatabaseRecordWrites.ONLY_FOR.getName(), owner == null ? null : owner.get(ProjectModel.ID));
                for (IntegerField number : List.of(DatabaseContainerKind.CONNECTION_LIMIT,
                        DatabaseContainerKind.CACHE_MB)) {
                    mapped.put(number.getName(), EngineConnections.setOn(engine, number));
                }
                worded(mapped, DatabaseEngineModel.FAILURE_REASON);
                if (mapped.containsKey(DatabaseEngineModel.IMAGE.getName())) {
                    // The image it runs, also where its row names none (Engine#imageOf).
                    mapped.put(DatabaseEngineModel.IMAGE.getName(), DatabaseEngines.runningImage(engine));
                }
                return mapped;
            }))
            .list(ResourceList.rows(table).chrome(CmsSupport.WIDE_LIST).facets().ruleFilters()
                .search(DatabaseEngineModel.NAME)
                .computed(Objects.requireNonNull(table.column(KIND_TEXT_COLUMN)),
                    (engine, request) -> CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE,
                        String.valueOf((Object) engine.get(DatabaseEngineModel.ENGINE))).asString(request.conduit()))
                .computed(Objects.requireNonNull(table.column(RUNNING_IMAGE_COLUMN)),
                    (engine, request) -> DatabaseEngines.runningImage(engine))
                .computed(Objects.requireNonNull(table.column(DATABASES_COLUMN)),
                    (engine, request) -> databaseCount(engine, request))
                .computed(Objects.requireNonNull(table.column(STATE_COLUMN)),
                    (engine, request) -> DatabaseVerdict.ofEngine(engine).cell())
                .computed(Objects.requireNonNull(table.column(WHO_COLUMN)),
                    (engine, request) -> audience(engine, request.conduit().memo(ENGINE_OWNERS,
                        () -> ProjectAllowances.ownersOf(Models.get(DatabaseEngineModel.class).find().all()))
                        .get(engine.get(DatabaseEngineModel.ID))).asString(request.conduit()))
                // Every linked server's database servers beside this one's, drawn from what each told (FO136).
                .held(HELD_ENGINES, DatabaseEngineModel.HOST_ID.getName())
                .build())
            .form(ResourceForm.<Row>of(ENGINE_FORM)
                .placedCreates(ClusterLists.PLACED)
                .bindings(engineBindings())
                .createDefaults((access, panel) -> DatabaseParts.engineDefaults(access))
                // A new ceiling recreates the engine container, and every database on it loses its connections until
                // it is back; while its engine keeps a named volume, its page says first that it moves, and how.
                .notice((engine, access) -> engine.get(DatabaseEngineModel.ID) == null ? null
                    : Objects.requireNonNullElse(ContainerVolumeMoves.toMove(DatabaseEngineModel.MODEL_ID,
                        engine.get(DatabaseEngineModel.ID)), HohenheimMicrocopy.DATABASE_ENGINE.of("resize_notice")))
                .build())
            .writes(ResourceMutations.rows()
                .create(call -> {
                    Object id = DatabaseWrites.createEngine(call.values());
                    reserve(call.access(), (Integer) id, call.values());
                    return id;
                })
                .update(call -> {
                    Row engine = Objects.requireNonNull(call.record());
                    DatabaseWrites.changeEngine(engine, call.values(), call.merged());
                    Boolean forEveryone = (Boolean) call.merged().get(DatabaseEngineModel.FOR_EVERYONE);
                    if (forEveryone != null && !forEveryone.equals(engine.get(DatabaseEngineModel.FOR_EVERYONE))) {
                        Row stored = Objects.requireNonNull(Models.get(DatabaseEngineModel.class)
                            .findById(engine.get(DatabaseEngineModel.ID)));
                        stored.set(DatabaseEngineModel.FOR_EVERYONE, forEveryone);
                        Models.get(DatabaseEngineModel.class).save(stored);
                    }
                    // Who may use it changes only when the save names it; a resize alone keeps the owner it has.
                    Map<String, Object> sent = call.values();
                    if (sent.containsKey(DatabaseEngineModel.FOR_EVERYONE.getName())
                            || sent.containsKey(DatabaseRecordWrites.ONLY_FOR.getName())) {
                        Row owner = ProjectAllowances.ownersOf(List.of(engine)).get(engine.get(DatabaseEngineModel.ID));
                        Map<String, Object> audience = new LinkedHashMap<>();
                        audience.put(DatabaseEngineModel.FOR_EVERYONE.getName(), forEveryone);
                        audience.put(DatabaseRecordWrites.ONLY_FOR.getName(),
                            sent.containsKey(DatabaseRecordWrites.ONLY_FOR.getName())
                                ? sent.get(DatabaseRecordWrites.ONLY_FOR.getName())
                                : owner == null ? null : owner.get(ProjectModel.ID));
                        reserve(call.access(), engine.get(DatabaseEngineModel.ID), audience);
                    }
                    return null;
                })
                .delete(DELETE_ENGINE)
                .build())
            // Deleting an engine destroys its container AND the volume every database sat on.
            .deleteConfirmation(DeleteConfirmation.<Row>of(DeleteConfirmation.body(
                    HohenheimMicrocopy.DATABASE_ENGINE.of("delete_confirm")))
                .forRow((engine,
                    request) -> DeleteConfirmation.body(HohenheimMicrocopy.DATABASE_ENGINE.of("delete_confirm")
                    .withArg("name", String.valueOf((Object) engine.get(DatabaseEngineModel.NAME))))))
            .actions(Stream.concat(DatabasePower.serverActions().stream(), Stream.of(forceDelete(FORCE_DELETE_ENGINE,
                HohenheimMicrocopy.DATABASE_ENGINE, engine -> engine.get(DatabaseEngineModel.NAME)))).toList())
            .tabs(ResourceTabs.<Row>of(List.of(DatabaseServerConnections.tab())).withHistory().withContributions())
            .build();
    }

    /**
     * @param owner  the project it belongs to (ProjectAllowances.ownersOf), null for none
     * @return who may use a database server: everyone, the one project it belongs to, or the operator alone
     */
    static @NonNull Microcopy audience(@NonNull Row server, @Nullable Row owner) {
        return audience(Boolean.TRUE.equals(server.get(DatabaseEngineModel.FOR_EVERYONE)),
            owner == null ? null : String.valueOf((Object) owner.get(ProjectModel.NAME)));
    }

    /**
     * @param ownerName the name of the one project a server not for everyone is for, null for none
     * @return who may use a database server, its own or a linked server's as told
     */
    static @NonNull Microcopy audience(boolean forEveryone, @Nullable String ownerName) {
        if (forEveryone) {
            return HohenheimMicrocopy.DATABASE_ENGINE.of("for_everyone");
        }
        return ownerName == null ? HohenheimMicrocopy.DATABASE_ENGINE.of("for_operator")
            : HohenheimMicrocopy.DATABASE_ENGINE.of("for_project").withArg("project", ownerName);
    }

    /** Gives the database server the audience its save names: everyone, or the one project its "Only for" names. */
    private static void reserve(@NonNull AccessContext access, int server, @NonNull Map<String, Object> values) {
        String onlyForName = DatabaseRecordWrites.ONLY_FOR.getName();
        Object onlyFor = values.containsKey(onlyForName) ? values.get(onlyForName) : null;
        Row project = onlyFor instanceof Number id ? Models.get(ProjectModel.class).findById(id.intValue()) : null;
        Object forEveryone = values.getOrDefault(DatabaseEngineModel.FOR_EVERYONE.getName(), Boolean.TRUE);
        ProjectAllowances.reserve(access, server, !Boolean.FALSE.equals(forEveryone), project);
    }

    /** The database servers of every server this one manages, as each told them. */
    private static final HeldRecords<Row> HELD_ENGINES = ClusterLists.declareRows(HohenheimIds.id("database_engine"),
            access -> List.copyOf(ClusterLists.rows(Models.get(DatabaseEngineModel.class),
                DatabaseEngineStates.KIND)),
            "held_band_database_engines", "list_database_engine_count")
        .cells(DatabaseParts::heldEngineCell)
        .health(DatabaseParts::heldEngineHealth)
        .build();

    /**
     * The databases of every server this one manages, as each told them (DatabaseStates): the made thing of a create
     * placed on one of them is shown here (PlacedCreateWrites lands on this list, its Server filter on that server).
     *
     * AIDEV-NOTE: a held database opens nothing and offers no action yet; its state, shown name, project, users and
     * newest backup are its server's told facts, never judged from this server's containers or rows.
     */
    private static final HeldRecords<Row> HELD_DATABASES = ClusterLists.declareRows(HohenheimIds.id("database"),
            access -> List.copyOf(ClusterLists.rows(Models.get(DatabaseModel.class), DatabaseStates.KIND)),
            "held_band_databases", "list_database_count")
        .cells(DatabaseParts::heldDatabaseCell)
        .health(DatabaseParts::heldDatabaseHealth)
        .build();

    /**
     * @return a held database's cell: its shown name, project, users and newest backup as its server told them, where
     *         it runs by the names its server keeps for its host and engine, every other column its stored value
     */
    private static @Nullable Object heldDatabaseCell(@NonNull Row row, @NonNull ColumnSpec column) {
        KeptRow database = (KeptRow) row;
        if (!database.readable()) {
            return DatabaseModel.NAME.getName().equals(column.name()) ? database.title() : null;
        }
        try {
            return toldDatabaseCell(database, column);
        } catch (ToldFacts.Unreadable unreadable) {
            return DatabaseModel.NAME.getName().equals(column.name()) ? database.title() : null;
        }
    }

    /** @throws ToldFacts.Unreadable for a told fact this build cannot read */
    private static @Nullable Object toldDatabaseCell(@NonNull KeptRow database, @NonNull ColumnSpec column) {
        if (DatabaseModel.NAME.getName().equals(column.name())) {
            return DatabaseStates.shownName(database);
        }
        if (PROJECT_COLUMN.equals(column.name())) {
            String project = DatabaseStates.project(database);
            return project == null ? RecordLinksCell.none(HohenheimMicrocopy.DATABASE_LIST.of("project_none"))
                : RecordLinksCell.of(new RecordLink(project, null));
        }
        if (USED_BY_COLUMN.equals(column.name())) {
            List<RecordLink> users = new ArrayList<>();
            for (String app : DatabaseStates.usedBy(database)) {
                users.add(new RecordLink(app, null));
            }
            return users.isEmpty() ? RecordLinksCell.none(HohenheimMicrocopy.DATABASE_OVERVIEW.of("used_by_none"))
                : RecordLinksCell.of(users);
        }
        if (LAST_BACKUP_COLUMN.equals(column.name())) {
            Microcopy unavailable = DatabaseStates.backupUnavailable(database);
            return backupCell(backupOf(database, DatabaseStates.newestBackup(database)), () -> unavailable,
                Objects.requireNonNull(RouteScope.currentConduit(), "a list draws for a request"));
        }
        if (RUNS_ON_COLUMN.equals(column.name())) {
            KeptRow engine = ClusterLists.byKey(Models.get(DatabaseEngineModel.class), DatabaseEngineStates.KIND)
                .get(ClusterLists.sibling(database, database.get(DatabaseModel.ENGINE_ID)));
            return DatabaseOverview.listedOn(database,
                engine != null ? engine.title() : "#" + database.get(DatabaseModel.ENGINE_ID))
                .asString(Objects.requireNonNull(RouteScope.currentConduit(), "a list draws for a request"));
        }
        return column.source() == null ? null : database.get(column.source().getName());
    }

    /** @return a held database's verdict as its server told it; a silent or unreadable one says so */
    private static @Nullable RecordHealth heldDatabaseHealth(@NonNull Row row) {
        return ClusterLists.toldHealth((KeptRow) row);
    }

    /**
     * @return a held database server's cell: its state as its server told it (a silent server's when it last
     *         answered), its databases counted among the databases kept of that server, every other column its own
     *         told value (its host a relation the framework titles from the hosts kept of that server)
     */
    private static @Nullable Object heldEngineCell(@NonNull Row row, @NonNull ColumnSpec column) {
        KeptRow engine = (KeptRow) row;
        if (STATE_COLUMN.equals(column.name())) {
            return ClusterLists.toldState(engine);
        }
        if (!engine.readable()) {
            return DatabaseEngineModel.NAME.getName().equals(column.name()) ? engine.title() : null;
        }
        if (DATABASES_COLUMN.equals(column.name())) {
            List<KeptRow> on = ClusterLists.grouped(Models.get(DatabaseModel.class), DatabaseModel.MODEL_ID,
                DatabaseModel.ENGINE_ID.getName()).get(ClusterLists.sibling(engine, engine.get(DatabaseEngineModel.ID)));
            return on == null ? 0L : (long) on.size();
        }
        // Who may use it and its kind, as its server told them, in the words this list says its own in (S3.5).
        Conduit conduit = Objects.requireNonNull(RouteScope.currentConduit(), "a list draws for a request");
        if (WHO_COLUMN.equals(column.name())) {
            return audience(Boolean.TRUE.equals(engine.get(DatabaseEngineModel.FOR_EVERYONE)),
                DatabaseEngineStates.onlyFor(engine)).asString(conduit);
        }
        if (KIND_TEXT_COLUMN.equals(column.name())) {
            return CmsSupport.enumValueLabel(DatabaseEngineModel.ENGINE,
                String.valueOf((Object) engine.get(DatabaseEngineModel.ENGINE))).asString(conduit);
        }
        return column.source() == null ? null : engine.get(column.source().getName());
    }

    /** @return a held database server's verdict as its server told it; a silent or unreadable one says so */
    private static @Nullable RecordHealth heldEngineHealth(@NonNull Row row) {
        return ClusterLists.toldHealth((KeptRow) row);
    }

    /** The host pick defaults to the local daemon, and the superuser to the shipped word. */
    private static @NonNull Map<String, Object> engineDefaults(@NonNull AccessContext access) {
        Map<String, Object> values = new LinkedHashMap<>(ENGINE_FORM.defaultValues());
        values.put(DatabaseEngineModel.HOST_ID.getName(), HostModel.localHostId());
        values.put(DatabaseEngineModel.ROOT_USER.getName(), "root");
        return values;
    }

    /** Every field describing the provisioned container is frozen once it exists, except the ceilings. */
    private static @NonNull List<ResourceFieldBinding> engineBindings() {
        return List.of(
            ResourceFieldBinding.storedState(DatabaseEngineModel.STATUS.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.NAME.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.ENGINE.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.IMAGE.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.HOST_ID.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.ROOT_USER.getName()),
            ResourceFieldBinding.frozenAfterCreate(DatabaseEngineModel.ROOT_PASSWORD.getName()),
            // Shown ONLY on a record that carries one.
            ProvisionedRecords.failureReasonWhenSet(DatabaseEngineModel.FAILURE_REASON));
    }

    /**
     * The engine's database count, off the request's memo: ONE grouped aggregate over every engine per rendered
     * list instead of one query per row.
     */
    private static long databaseCount(@NonNull Row engine, @NonNull PanelRequest request) {
        Integer engineId = engine.get(DatabaseEngineModel.ID);
        if (engineId == null) {
            return 0;
        }
        return request.conduit().memo(DATABASE_COUNTS, DatabaseParts::countDatabasesPerEngine)
            .getOrDefault(engineId, 0L);
    }

    /** @return engine id -> managed database count, for every engine holding one */
    private static @NonNull Map<Integer, Long> countDatabasesPerEngine() {
        return Models.get(DatabaseModel.class).find().where(DatabaseModel.ENGINE_ID.isNotNull())
            .countBy(DatabaseModel.ENGINE_ID);
    }
}
