package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.instance.InstanceAttachmentOperations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseContentLock;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseWrites;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.mcp.ToolArgumentWord;
import be.elevenways.hohenheim.server.project.ProjectMoves;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The managed-database tier's creates and changes as operations: a database, a shared engine and an app's attachment
 * of a database, each through its panel resource ({@link PanelRecordWrites}).
 *
 * AIDEV-NOTE: a database's password goes in and never comes out. A change carrying {@code password} or
 * {@code generate_password} is the password change's own: its gate and availability decide (the Change password
 * button's offer), then the same writer stores it. The fields describing a provisioned container are frozen after
 * create in the panel, so here they are create-only: a change naming one is refused by name.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class DatabaseRecordWrites {

    /** The argument setting a new generated password on a database. */
    public static final String GENERATE_PASSWORD = "generate_password";

    /**
     * THE argument naming the database server a new database goes on, for every caller: an administrator's write
     * posts it into the record's engine column, the /manage twin's into its own pick ({@link #DATABASE_SERVER}), since
     * the twin withholds the column (HostFields); which servers a caller may name is the allocation's gate
     * (ProjectAllowances.databasePlace).
     */
    public static final String ENGINE = ToolArgumentWord.DATABASE_SERVER.word();

    /** The argument naming the server a database or a database server runs on. */
    public static final String HOST = ToolArgumentWord.SERVER.word();

    /** The argument naming the app a database is attached to. */
    public static final String APP = "app";

    /** The argument naming the database an app is attached to. */
    public static final String DATABASE = "database";

    private static final BooleanField GENERATE = BooleanField.builder(GENERATE_PASSWORD).defaultValue(false)
        .help(HohenheimMicrocopy.HELP.of("database_generate_password")).build();

    /**
     * The project a database server that is not for everyone belongs to: no column, the one project allowed it
     * (ProjectAllowances.reserve), set beside the server's own fields; it names a project, so a read says its code and
     * name.
     */
    public static final IntegerField ONLY_FOR = IntegerField.builder().name("only_for")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("only_for"))
        .help(HohenheimMicrocopy.HELP.of("database_server_only_for"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(ProjectModel.MODEL_ID))
        .build();

    /**
     * The app a new database is attached to as it is made: no column, the attachment it makes, so only a create's form
     * takes it; the list's apps column has a name of its own, so a binding hiding this entry hides no cell.
     */
    public static final IntegerField USED_BY = IntegerField.builder().name("used_by")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database_used_by"))
        .help(HohenheimMicrocopy.HELP.of("database_used_by"))
        .attribute(FieldAttributes.VISIBLE_IN, Set.of(EditView.CREATE))
        .build();

    /**
     * The database server a new database of the /manage twin goes on: no column of its form, since a database's server
     * is a host-naming field a tenant never selects by (HostFields); written as the record's engine by the funnel. A
     * create's question alone: a database's own page never says where it lives (board FO135 Databases).
     */
    public static final IntegerField DATABASE_SERVER = IntegerField.builder().name("database_server")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database_server"))
        .help(HohenheimMicrocopy.HELP.of("database_server_pick"))
        .attribute(FieldAttributes.VISIBLE_IN, Set.of(EditView.CREATE))
        .build();

    /** The project a new database is made into: no column, its owner (TenantDatabases.allocate), so a create's alone. */
    public static final IntegerField PROJECT = IntegerField.builder().name(TenantDatabases.PROJECT_FIELD)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project"))
        .help(HohenheimMicrocopy.HELP.of("database_project"))
        .attribute(FieldAttributes.VISIBLE_IN, Set.of(EditView.CREATE))
        .build();

    /** A managed database's create and change. */
    public static final PanelRecordWrites DATABASES = PanelRecordWrites.of("database", DatabaseModel.MODEL_ID,
            SubjectType.record(DatabaseModel.REF), DatabaseModel.ID, HohenheimSlugs.DATABASES)
        .createOnly(List.of(DatabaseModel.NAME, DatabaseModel.ENGINE, DatabaseModel.PLACEMENT))
        .linkWithheldOnTwin(ENGINE, HohenheimMicrocopy.HELP.of("database_engine_code"), DatabaseModel.ENGINE_ID,
            DATABASE_SERVER, DatabaseEngineModel.MODEL_ID)
        .createOnly(List.of(DatabaseModel.DB_NAME, DatabaseModel.DB_USER, DatabaseModel.DB_PASSWORD,
            DatabaseModel.IMAGE, DatabaseModel.EPHEMERAL))
        .settings(List.of(DatabaseModel.MEMORY_LIMIT_MB, DatabaseModel.CPU_LIMIT, DatabaseModel.DUMPS_KEPT))
        // Where its dumps go: the storage named by code, the app's own argument name for its backups' storage.
        .link(AppKindWrites.BACKUP_TARGET, HohenheimMicrocopy.HELP.of("database_backup_target_code"),
            DatabaseModel.BACKUP_TARGET_ID, BackupTargetModel.MODEL_ID, false)
        .link(HOST, HohenheimMicrocopy.HELP.of("database_host_code"), DatabaseModel.HOST_ID, HostModel.MODEL_ID, true)
        // The /manage twin's own: the app it is attached to as it is made; and the project it is made into, which the
        // operator's form names too.
        .link(USED_BY.getName(), HohenheimMicrocopy.HELP.of("database_used_by_code"), USED_BY,
            InstanceModel.MODEL_ID, true)
        .link(PROJECT.getName(), HohenheimMicrocopy.HELP.of("database_project_code"), PROJECT, ProjectModel.MODEL_ID,
            true)
        // Beside them, the project it is put into or taken out of (ProjectMoves), by the create's own argument.
        .also(List.of(KindSettingsWrites.entryOf(DatabaseModel.DB_PASSWORD), Plain.of(GENERATE),
            Plain.of(VolumeOperations.QUOTA_MB), KindSettingsWrites.entryOf(DatabaseModel.IMAGE),
            OperationForms.recordId(PROJECT.getName(), HohenheimMicrocopy.HELP.of("database_project_code"),
                ProjectModel.MODEL_ID, false)),
            DatabaseRecordWrites::databaseChange)
        .sayingOnChange((database, changed) -> changed.contains(PROJECT.getName())
            ? ProjectMoves.said(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID)) : null)
        // A new password is set inside the engine: a change runs outside the receipt's transaction, as that does.
        .changesAs(CmsCommands.EXTERNAL)
        .build();

    /** A shared engine's create and change. */
    public static final PanelRecordWrites ENGINES = PanelRecordWrites.of("database_engine",
            DatabaseEngineModel.MODEL_ID, SubjectType.record(DatabaseEngineModel.REF), DatabaseEngineModel.ID,
            HohenheimSlugs.DATABASE_ENGINES)
        .createOnly(List.of(DatabaseEngineModel.NAME, DatabaseEngineModel.ENGINE, DatabaseEngineModel.ROOT_USER,
            DatabaseEngineModel.ROOT_PASSWORD, DatabaseEngineModel.IMAGE))
        .settings(List.of(DatabaseEngineModel.MEMORY_LIMIT_MB, DatabaseEngineModel.CPU_LIMIT,
            DatabaseContainerKind.CONNECTION_LIMIT, DatabaseContainerKind.CACHE_MB, DatabaseEngineModel.FOR_EVERYONE))
        .sayingOnCreate(DatabaseServerConnections::saidOnCreate)
        .sayingOnChange(DatabaseServerConnections::saidOnChange)
        .link(HOST, HohenheimMicrocopy.HELP.of("database_engine_host_code"), DatabaseEngineModel.HOST_ID,
            HostModel.MODEL_ID, true)
        .link(ONLY_FOR.getName(), HohenheimMicrocopy.HELP.of("database_server_only_for_code"), ONLY_FOR,
            ProjectModel.MODEL_ID, false)
        // Its data folder's size limit, set here as the folder's own volume_set is not offered for it (R18B D3).
        .also(List.of(Plain.of(VolumeOperations.QUOTA_MB), KindSettingsWrites.entryOf(DatabaseEngineModel.IMAGE)),
            (engine, input, sent, caller) -> {
                Runnable image = engineImageChange(engine, input, sent);
                Runnable sizeLimit = sizeLimitChange(DatabaseEngineModel.MODEL_ID, engine.get(DatabaseEngineModel.ID),
                    input, sent);
                return () -> {
                    image.run();
                    sizeLimit.run();
                };
            })
        // A new size limit is a quota on the host: a change runs outside the receipt's transaction, as that does.
        .changesAs(CmsCommands.EXTERNAL)
        .build();

    /** An app's attachment of a database: made once, only its variable prefix changing after. */
    public static final PanelRecordWrites ATTACHMENTS = PanelRecordWrites.of("database_link",
            InstanceDatabaseModel.MODEL_ID, InstanceAttachmentOperations.DATABASE_LINK, InstanceDatabaseModel.ID,
            HohenheimSlugs.INSTANCE_DATABASES)
        // The app is the attachment's fixed parent: the attachment is made under it, as from that app's tab.
        .parent(APP, HohenheimMicrocopy.HELP.of("database_link_app"), InstanceDatabaseModel.INSTANCE_ID,
            InstanceModel.MODEL_ID)
        .link(DATABASE, HohenheimMicrocopy.HELP.of("database_link_database"), InstanceDatabaseModel.DATABASE_ID,
            DatabaseModel.MODEL_ID, true)
        .settings(List.of(InstanceDatabaseModel.ENV_PREFIX))
        .build();

    private DatabaseRecordWrites() {
    }

    /** A database's change: its image, password, data folder's size limit and project, each judged first. */
    private static @NonNull Runnable databaseChange(@NonNull Row database, OperationInput.@NonNull Values input,
                                                    @NonNull Set<String> sent, @NonNull AccessContext caller) {
        Runnable image = databaseImageChange(database, input, sent);
        Runnable password = passwordChange(database, input, sent, caller);
        Runnable sizeLimit = sizeLimitChange(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID), input, sent);
        Runnable project = sent.contains(PROJECT.getName()) ? ProjectMoves.judged(caller, DatabaseModel.MODEL_ID,
            Objects.requireNonNull(database.get(DatabaseModel.ID)), input.get(PROJECT.getName())) : () -> { };
        return () -> {
            image.run();
            password.run();
            sizeLimit.run();
            project.run();
        };
    }

    /**
     * Judges an image a database's change names against the image it RUNS (a shared one's is its server's, whatever
     * its own column says) and returns its write: a pin of the same image line ({@link ManagedDatabase.Engine#lineOf})
     * stored on a dedicated database, for its next recreate.
     *
     * AIDEV-NOTE: a database's files belong to the major version that wrote them, so another line is refused in words
     * that say how to move instead (a new database of that image, which lands on a server of its line, and a restore).
     * A database on a shared server runs its server's image: a pin of it is that server's change.
     *
     * @throws Violations on {@code image}: {@code database_image_fixed}, {@code database_shared_image_pin}
     */
    private static @NonNull Runnable databaseImageChange(@NonNull Row database, OperationInput.@NonNull Values input,
                                                         @NonNull Set<String> sent) {
        String asked = askedImage(input, sent);
        if (asked.isEmpty()) return () -> { };
        EngineHost serving = EngineHost.serving(database);
        String running = serving.resolvedImage();
        if (asked.isEmpty() || asked.equals(running)) return () -> { };
        String name = Objects.toString(database.get(DatabaseModel.NAME), "");
        requireSameLine(serving.engine(), running, asked, name, "database_image_fixed");
        if (serving.shared()) {
            throw Violations.ofField(DatabaseModel.IMAGE.getInputName(), asked,
                HohenheimMicrocopy.VIOLATIONS.of("database_shared_image_pin").withArg("name", name)
                    .withArg("server", serving.name()).withArg("running", running).withArg("image", asked));
        }
        int id = database.get(DatabaseModel.ID);
        return () -> Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(id))
            .assign(DatabaseModel.IMAGE, asked).updateAll();
    }

    /**
     * {@link #databaseImageChange} of a database server: a pin of the same line stored for its next recreate.
     *
     * @throws Violations on {@code image}: {@code database_server_image_fixed}
     */
    private static @NonNull Runnable engineImageChange(@NonNull Row engine, OperationInput.@NonNull Values input,
                                                       @NonNull Set<String> sent) {
        String asked = askedImage(input, sent);
        EngineHost host = EngineHost.ofEngine(engine);
        String running = host.resolvedImage();
        if (asked.isEmpty() || asked.equals(running)) return () -> { };
        requireSameLine(host.engine(), running, asked, host.name(), "database_server_image_fixed");
        int id = engine.get(DatabaseEngineModel.ID);
        return () -> Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(id))
            .assign(DatabaseEngineModel.IMAGE, asked).updateAll();
    }

    /** @return the image a change names, trimmed; empty when it names none */
    private static @NonNull String askedImage(OperationInput.@NonNull Values input, @NonNull Set<String> sent) {
        String argument = DatabaseModel.IMAGE.getInputName();
        if (!sent.contains(argument) || input.get(argument) == null) return "";
        return String.valueOf(input.get(argument)).trim();
    }

    /** @throws Violations {@code refusal} on {@code image} when the asked image is of another line than the running */
    private static void requireSameLine(ManagedDatabase.@NonNull Engine engine, @NonNull String running,
                                        @NonNull String asked, @NonNull String name, @NonNull String refusal) {
        if (!engine.lineOf(running).equals(engine.lineOf(asked))) {
            throw Violations.ofField(DatabaseModel.IMAGE.getInputName(), asked, HohenheimMicrocopy.VIOLATIONS.of(refusal)
                .withArg("name", name).withArg("running", running).withArg("image", asked));
        }
    }

    /**
     * Judges a database server's (or a dedicated database's) data folder size limit, as the folder's own form judges
     * one, and returns its write: the folder's quota set on its host at once, as volume_set does for an app's.
     *
     * @throws Violations naming {@code size_limit_mb} for a limit that is not positive, or for a shared database, whose
     *                    folder is its server's
     */
    private static @NonNull Runnable sizeLimitChange(@NonNull Identifier model, int recordId,
                                                     OperationInput.@NonNull Values input, @NonNull Set<String> sent) {
        String name = VolumeOperations.QUOTA_MB.getInputName();
        if (!sent.contains(name)) return () -> { };
        Integer megabytes = input.get(name) instanceof Number given ? given.intValue() : null;
        Long bytes = VolumeOperations.quotaBytes(megabytes);
        if (DatabaseModel.MODEL_ID.equals(model)) {
            // A database in a move, a dump or a restore is busy: its folder is no one else's to change meanwhile.
            DatabaseContentLock.requireIdleOrHeldHere(recordId);
        }
        Row engine = DatabaseInstances.ownedByRecord(model, recordId);
        Row folder = engine == null ? null : InstanceVolumes.declaredFor(engine.get(InstanceModel.ID)).stream()
            .filter(volume -> DatabaseContainerKind.DATA_FOLDER.equals(volume.get(InstanceVolumeModel.NAME)))
            .findFirst().orElse(null);
        if (folder == null) {
            throw Violations.ofField(name, megabytes, HohenheimMicrocopy.VIOLATIONS.of(engine == null
                ? "database_size_limit_not_own" : "database_size_limit_no_folder"));
        }
        int engineId = engine.get(InstanceModel.ID);
        return () -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, model, recordId,
            () -> InstanceVolumes.declareOnHost(engineId, DatabaseContainerKind.DATA_FOLDER,
                folder.get(InstanceVolumeModel.CONTAINER_PATH), bytes,
                Boolean.TRUE.equals(folder.get(InstanceVolumeModel.EXCLUSIVE)), null));
    }

    /**
     * Judges the password the call gave, or a generated one, as the Change password button is judged (refused where
     * that button is not offered or is dead, in its words) before anything is written.
     *
     * @return the write setting it, as that button's own writer does
     */
    private static @NonNull Runnable passwordChange(@NonNull Row database, OperationInput.@NonNull Values input,
                                                    @NonNull Set<String> sent, @NonNull AccessContext caller) {
        String passwordName = DatabaseModel.DB_PASSWORD.getInputName();
        Object typed = input.get(passwordName);
        boolean generate = Boolean.TRUE.equals(input.get(GENERATE_PASSWORD));
        if (generate && typed != null) {
            throw Violations.ofField(GENERATE_PASSWORD, true,
                HohenheimMicrocopy.VIOLATIONS.of("database_password_twice"));
        }
        if (!generate && typed == null) return () -> { };
        switch (OperationPipeline.offer(DatabaseParts.CHANGE_PASSWORD, caller, database)) {
            case OperationPipeline.Offer.Hidden hidden -> throw new DomainRefusal(ZenitRefusalReason.FORBIDDEN,
                "the caller may not change this database's password");
            case OperationPipeline.Offer.Unavailable dead -> throw Violations.ofField(passwordName, null,
                dead.reason());
            case OperationPipeline.Offer.Available available -> { }
        }
        Secret password = typed == null ? null
            : typed instanceof Secret given ? given : Secret.of(String.valueOf(typed));
        return () -> DatabaseWrites.changePassword(database, password);
    }
}
