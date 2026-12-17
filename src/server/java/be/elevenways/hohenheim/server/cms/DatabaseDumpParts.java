package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContentLock;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.RestoreRunWords;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.protoblast.common.key.IdentityKey;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The stored dumps of the managed databases on the operator's panel: a database's Backups tab lists them, and each
 * complete one restores into a NEW database or in place, both background runs; an OUTSIDE dump (a file of an app's or a
 * site's tree, or the Restore tab's upload) restores in place into a database, a background run as well.
 *
 * AIDEV-NOTE: both restores are OPERATOR-ONLY, twice: their authorizer refuses anyone else and
 * {@code DatabaseService.restoreFromFile} refuses a tenant-originated call underneath (an uploaded or stored dump is
 * SQL run as the engine superuser). The in-place restore first stores a fresh dump of the database (the tenant-restore
 * rule: in place always takes a backup first, and its confirmation says so). A dump outlives its database
 * (ResourceParent.survivingArchive), so the dump of a deleted database still restores into a new one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseDumpParts {

    /** The subject of every dump operation: one ledger row. */
    public static final SubjectType<Row> DUMP = SubjectType.record(DatabaseDumpModel.REF);

    /** The database a restore into a new one creates, attached to its run. */
    private static final SubjectType<Row> DATABASE = SubjectType.record(DatabaseModel.REF);

    private static final OperationCommand COMMAND = OperationCommand.perSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The new database's name, the restore-to-new's one input. */
    public static final StringField NEW_NAME = StringField.builder(DatabaseModel.NAME.getName())
        .required()
        .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_new_name"))
        .help(HohenheimMicrocopy.DATABASE_DUMP.of("dump_new_name_help"))
        .build();

    /**
     * Where the new database goes: left out, where {@link DatabaseRestores#landingsOf} puts it asked nothing, which
     * the confirmation and the dump's read say before anything is made.
     */
    public static final FormEntry NEW_PLACEMENT = Plain.of(DatabaseModel.PLACEMENT)
        .withHelp(record -> HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_placement_help"));

    /**
     * The database server the new database goes on, by its code, as database_set takes it: left out, where
     * {@link DatabaseRestores#landingsOf} puts it.
     */
    public static final FormEntry NEW_DATABASE_SERVER = OperationForms.recordId(DatabaseRecordWrites.ENGINE,
        HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_server_help"), DatabaseEngineModel.MODEL_ID, false);

    /** The memory a new database of its own may use, as database_set takes it; left out, its engine's own. */
    public static final FormEntry NEW_MEMORY = Plain.of(DatabaseModel.MEMORY_LIMIT_MB)
        .withHelp(record -> HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_memory_help"));

    /**
     * @param name           the new database's name
     * @param placement      where it goes ({@link DatabaseModel#PLACEMENT}), null for where it lands asked nothing
     * @param database_server the database server it goes on, null for where it lands
     * @param memory_limit_mb the memory a database of its own may use, null for its engine's own
     */
    public record RestoreInput(@Nullable String name, @Nullable String placement, @Nullable Integer database_server,
                               @Nullable Integer memory_limit_mb) {
    }

    /**
     * Restores the dump into a new database where {@link DatabaseRestores#landingsOf} puts it, of its kind and image;
     * answers the new database's id.
     */
    public static final Operation<Row, RestoreInput, Integer> RESTORE_TO_NEW =
        Operation.declare(HohenheimIds.id("restore_database_dump"))
            .happened(OperationSentences.of("restore_database_dump"))
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_new"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("restore_database_dump_description"))
            .icon(Icon.of("clone"))
            .one(DUMP)
            .verb(HohenheimVerbs.RESTORE_TO_NEW)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(NEW_NAME).add(NEW_PLACEMENT).add(NEW_DATABASE_SERVER)
                    .add(NEW_MEMORY).build(), RestoreInput.class,
                values -> new RestoreInput(values.get(NEW_NAME.getName()) instanceof String name ? name : null,
                    placement(text(values.get(NEW_PLACEMENT.name()))),
                    RawValues.positiveInt(values.get(NEW_DATABASE_SERVER.name())),
                    RawValues.positiveInt(values.get(NEW_MEMORY.name())))))
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("restore", HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_new_step"))))
            .register();

    /**
     * @return a caller's placement, refused at the call when it names none there is, before a run starts
     * @throws Violations {@code database_placement_unknown}
     */
    private static @Nullable String placement(@Nullable String chosen) {
        DatabaseRestores.requirePlacement(chosen);
        return chosen;
    }

    /** Stores a fresh dump of the dump's database, then restores the dump into it; answers the fresh dump's id. */
    public static final Operation<Row, Void, Integer> RESTORE_IN_PLACE =
        Operation.declare(HohenheimIds.id("restore_database_dump_in_place"))
            .happened(OperationSentences.of("restore_database_dump_in_place"))
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_in_place"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("restore_database_dump_in_place_description"))
            .icon(Icon.of("clock-rotate-left"))
            .one(DUMP)
            .verb(HohenheimVerbs.RESTORE_IN_PLACE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("restore", HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_in_place_step"))))
            .register();

    /** The app whose volumes hold an outside dump. */
    private static final FormEntry DUMP_APP = OperationForms.recordId("app",
        HohenheimMicrocopy.DATABASE_DUMP.of("dump_file_app_help"), InstanceModel.MODEL_ID, false);

    /** The site whose own files hold an outside dump. */
    public static final FormEntry DUMP_SITE = OperationForms.recordId("site",
        HohenheimMicrocopy.DATABASE_DUMP.of("dump_file_site_help"), SiteModel.MODEL_ID, false);

    /** The outside dump's path in its app's or site's files. */
    public static final StringField DUMP_PATH = StringField.builder("path")
        .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_file_path"))
        .help(HohenheimMicrocopy.DATABASE_DUMP.of("dump_file_path_help"))
        .build();

    /**
     * The upload the Restore tab staged ({@link DatabaseRestores.OutsideDump.Staged}), attached by that route only
     * after the pipeline admitted the call; the run owns it, and its staging directory, from then on.
     */
    public static final IdentityKey<Path> STAGED_DUMP = IdentityKey.create("hohenheim_database_staged_dump");

    /**
     * @param app  the app holding the dump, by its full id once the pipeline read its code
     * @param site the site holding the dump, by its full id
     * @param path the dump's path there
     */
    public record FileInput(@Nullable String app, @Nullable String site, @Nullable String path) {

        /** The Restore tab's upload: it names no tree file, its dump rides {@link #STAGED_DUMP}. */
        public static final FileInput STAGED = new FileInput(null, null, null);
    }

    /**
     * Restores an outside dump into the database in place, after a fresh dump of it; answers the fresh dump's id.
     *
     * AIDEV-NOTE: THE restore of a dump made elsewhere, for every surface: an assistant names a file it put in an
     * app's volumes or a site's files (SFTP, an extract), the Restore tab's upload rides {@link #STAGED_DUMP}. Like the
     * stored dump's restores it is the operator's alone ({@code DatabaseService.restoreFromFile} refuses a tenant
     * underneath: a dump is SQL run as the engine's superuser); the file is read as the caller, through the file
     * manager's own checks.
     */
    public static final Operation<Row, FileInput, Integer> RESTORE_FILE =
        Operation.declare(HohenheimIds.id("restore_database_from_file"))
            .happened(OperationSentences.of("restore_database_from_file"))
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_file"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("restore_database_from_file_description"))
            .icon(Icon.of("upload"))
            .one(DATABASE)
            .verb(HohenheimVerbs.RESTORE_IN_PLACE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .input(OperationInput.of(FormSpec.builder().add(DUMP_APP).add(DUMP_SITE).add(DUMP_PATH).build(),
                FileInput.class, DatabaseDumpParts::fileInput))
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("fetch", HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_file_fetch_step")),
                OperationSteps.step("restore", HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_in_place_step"))))
            .register();

    /** Removes a settled dump's artifact from its target with the row; refused while the target cannot be reached. */
    public static final Operation<Row, Void, Integer> DELETE =
        Operation.declare(HohenheimIds.id("delete_database_dump"))
            .happened(OperationSentences.of("delete_database_dump"))
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_database_dump_description"))
            .icon(Icon.TRASH)
            .one(DUMP)
            .verb(OperationVerb.DELETE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .result(Integer.class)
            .command(COMMAND)
            .register();

    static {
        // AIDEV-NOTE: even the starter's own run can predate the client-output boundary. Every run reader
        // (including the panel's live part and both assistant reads) goes through this model. An operator reads the
        // run as it was stored, its ERROR the real cause; a tenant reads the projection.
        OperationRunModel.SCHEMA.addAfterFindHook(found -> {
            if (WithheldFailure.showsDetail(RouteScope.currentConduit())) return;
            for (Row row : found.getRows()) {
                if (!row.has(OperationRunModel.OPERATION)) continue;
                String operation = row.get(OperationRunModel.OPERATION);
                if (RESTORE_FILE.id().toString().equals(operation) || RESTORE_TO_NEW.id().toString().equals(operation)
                        || RESTORE_IN_PLACE.id().toString().equals(operation)) {
                    RestoreRunWords.read(row);
                }
            }
        });
        // AIDEV-NOTE: a host with no room refuses the call before a run starts, in the words its booking would refuse
        // with, judged where THIS call puts it (LE9, 2026-12-17): an availability judged where it lands asked nothing,
        // so a call naming a database server with room, or less memory, was refused in the words of another landing.
        OperationHandlers.attach(RESTORE_TO_NEW)
            .applies(DatabaseDumpModel::isRestorable)
            .preflight((dump, input) -> {
                RestoreInput asked = Objects.requireNonNull(input, "the restore names its database");
                Microcopy refused = DatabaseRestores.newDatabaseRefusal(dump, DatabaseRestores.landingOf(dump,
                    asked.placement(), asked.database_server()), asked.memory_limit_mb());
                if (refused != null) {
                    throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE,
                        "no room for the new database where it lands", refused).asFinalReport();
                }
            })
            .handle(call -> {
                RestoreInput input = Objects.requireNonNull(call.input(), "the restore names its database");
                // Where it goes is settled before anything is made, and said with what was made.
                DatabaseRestores.Landing landing = DatabaseRestores.landingOf(call.subject(), input.placement(),
                    input.database_server());
                DatabaseRestores.Restored restored = DatabaseRestores.restoreToNew(new DatabaseService(),
                    call.subject().get(DatabaseDumpModel.ID), Objects.requireNonNullElse(input.name(), ""), landing,
                    input.memory_limit_mb());
                Row created = restored.record();
                call.attachSubject(DATABASE, created);
                call.reportStepDone(restored.line(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restored_new")
                    .withArg("name", TenantDatabases.shownName(created)).withArg("where", landing.words())));
                return created.get(DatabaseModel.ID);
            });
        OperationHandlers.attach(RESTORE_IN_PLACE)
            .applies(dump -> DatabaseDumpModel.isRestorable(dump)
                && dump.get(DatabaseDumpModel.DATABASE_ID) != null)
            .handle(call -> {
                DatabaseRestores.Restored restored = DatabaseRestores.restoreInPlace(new DatabaseService(),
                    call.subject().get(DatabaseDumpModel.ID));
                Row before = restored.record();
                call.reportStepDone(restored.line(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restored_in_place")
                    .withArg("name", PageShownNames.ofDump(call.subject()))
                    .withArg("before", taken(before))));
                return before.get(DatabaseDumpModel.ID);
            });
        // The Restore tab's own preconditions (it serves, a dump of it can be stored), then a dump or restore of it
        // already running: each refuses the call before a run starts, in its words.
        OperationHandlers.attach(RESTORE_FILE)
            .availability(Availability.batch((databases, access) -> restoreFileUnavailable(databases)))
            .handle(call -> {
                Path staged = call.attachment(STAGED_DUMP);
                DatabaseRestores.OutsideDump dump = staged != null ? new DatabaseRestores.OutsideDump.Staged(staged)
                    : treeFile(Objects.requireNonNull(call.input(), "the restore names its file"));
                Row database = call.subject();
                DatabaseRestores.Restored restored;
                try {
                    restored = DatabaseRestores.restoreOutsideInPlace(new DatabaseService(), database, dump,
                        () -> call.reportStepDone(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_file_fetched")));
                } catch (Violations refused) {
                    if (!InstanceOperationLock.refusedAsBusy(refused)) throw refused;
                    throw OperationRuns.failed(refused.all().getFirst().message());
                }
                Row before = restored.record();
                // Include the safe completion in the outcome as well as the step.
                Microcopy words = restored.line(HohenheimMicrocopy.DATABASE_DUMP.of("dump_restored_in_place")
                    .withArg("name", TenantDatabases.shownName(database)).withArg("before", taken(before)));
                call.reportStepDone(words);
                call.reportOutcome(words);
                return before.get(DatabaseDumpModel.ID);
            });
        // A row still uploading is its upload's to settle: deleting it would orphan the artifact the upload commits.
        OperationHandlers.attach(DELETE)
            .applies(DatabaseDumpModel::isSettled)
            .handle(call -> {
                DatabaseBackups.delete(call.subject());
                return 1;
            });
        // A dump's read says where a restore of it into a new database lands asked nothing, as its confirmation does.
        RecordReadLines.register(DatabaseDumpModel.MODEL_ID, DatabaseDumpParts.class, DatabaseDumpParts::readLines);
    }

    /** The name of a dump's read line saying where a restore of it into a new database lands. */
    public static final String LANDS_LINE = "restore_new_lands";

    /** @return per restorable dump among a read's keys, where a restore of it into a new database lands */
    private static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                             @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Row> dumps = Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.ID.in(ids)).all()
            .stream().filter(DatabaseDumpModel::isRestorable).toList();
        List<DatabaseRestores.@Nullable Landing> landings = DatabaseRestores.landingsOf(dumps, null);
        List<@Nullable Microcopy> refusals = DatabaseRestores.newDatabaseRefusals(dumps);
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        for (int at = 0; at < dumps.size(); at++) {
            DatabaseRestores.Landing landing = landings.get(at);
            if (landing != null) {
                // Where it lands asked nothing, and what a host without room says of that before anything is made.
                Microcopy refused = refusals.get(at);
                Microcopy words = refused == null ? landing.words() : HohenheimMicrocopy.DATABASE_DUMP
                    .of("dump_lands_no_room").withArg("lands", landing.words()).withArg("why", refused);
                lines.put(String.valueOf((Object) dumps.get(at).get(DatabaseDumpModel.ID)),
                    List.of(new RecordReadLines.Line(LANDS_LINE, access.text(words))));
            }
        }
        return lines;
    }

    private DatabaseDumpParts() {
    }

    /** The dump ledger's list shape, beside the instance backups' (BackupLedgerList). */
    private static final BackupLedgerList LEDGER_LIST = new BackupLedgerList(DUMP, HohenheimSlugs.DATABASE_DUMPS,
        HohenheimMicrocopy.DATABASE_DUMP.of("dump_plural"), HohenheimMicrocopy.DATABASE_DUMP.of("dump_singular"), 51,
        DatabaseDumpParts::title, DELETE, DatabaseDumpModel.CREATED_AT, DatabaseDumpModel.STATUS,
        DatabaseDumpModel.SIZE_BYTES, DatabaseDumpModel.TARGET_ID, DatabaseDumpModel.REMOTE_KEY, null);

    /** @return the operator's dumps: each database's, its Backups tab's rows, restorable from their row */
    public static @NonNull PanelResource<Row> admin() {
        return LEDGER_LIST.resource(HohenheimIds.id("database_dump"),
                ResourceParent.of(HohenheimSlugs.DATABASES, DatabaseDumpModel.DATABASE_ID)
                    .tab(HohenheimSlugs.Tab.BACKUPS).survivingArchive(),
                List.of(ColumnSpec.fromField(DatabaseDumpModel.DATABASE_NAME).filterable().build()), true,
                List.of(ColumnSpec.fromField(DatabaseDumpModel.ENGINE).hidden().build()),
                list -> list.emptyDescription(HohenheimMicrocopy.DATABASE_DUMP.of("dump_empty")))
            .actions(List.of(restoreToNew(), restoreInPlace()))
            .tabs(ResourceTabs.<Row>of(List.of(RecordOverview.<Row>fields())).withContributions())
            .build();
    }

    /** A database's Backups tab: its dumps, newest first, with Back up now offered where it has none. */
    public static @NonNull ChildList<Row> tab() {
        return ChildList.<Row>of(admin())
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_tab"))
            .icon(Icon.of("box-archive"))
            .lead(HohenheimMicrocopy.DATABASE_DUMP.of("dump_lead"))
            .hide(HohenheimSlugs.DATABASE_DUMPS, DatabaseDumpModel.DATABASE_NAME.getName())
            .parentActions(HohenheimSlugs.DATABASE_DUMPS, DatabaseParts.BACK_UP_NOW.id());
    }

    /** A dump is named by when it was taken, read on each reader's own clock. */
    static @NonNull Microcopy title(@NonNull Row dump) {
        return taken(dump);
    }

    private static @NonNull Microcopy taken(@NonNull Row dump) {
        Instant at = dump.get(DatabaseDumpModel.CREATED_AT);
        return at != null ? HohenheimMicrocopy.DATABASE_DUMP.of("dump_title_taken").withArg("at", at)
            : Microcopy.literal("#" + dump.get(DatabaseDumpModel.ID));
    }

    /**
     * @return per database: why an outside dump cannot be restored into it now, null where it can; a dump or
     *         restore of it running first, then the Restore tab's own preconditions ({@link DatabaseRestorePage})
     */
    private static @NonNull List<@Nullable Microcopy> restoreFileUnavailable(@NonNull List<? extends Row> databases) {
        List<@Nullable Microcopy> refusals = new ArrayList<>();
        for (Row database : databases) {
            Microcopy refusal;
            try {
                DatabaseContentLock.requireIdle(database.get(DatabaseModel.ID));
                refusal = DatabaseRestorePage.restoreRefusal(database);
            } catch (DomainRefusal busy) {
                refusal = busy.shown();
            }
            refusals.add(refusal);
        }
        return refusals;
    }

    /**
     * Reads a caller's file input, refusing at the call one that names no tree file: before a run starts and before
     * the fresh dump it would take, since every argument it needs is known now.
     *
     * @throws Violations {@code database_dump_file_source} unless exactly one of app or site and a path are named
     */
    private static @NonNull FileInput fileInput(OperationInput.@NonNull Values values) {
        FileInput input = new FileInput(text(values.get(DUMP_APP.name())), text(values.get(DUMP_SITE.name())),
            values.get(DUMP_PATH));
        if ((input.app() == null) == (input.site() == null) || text(input.path()) == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_dump_file_source"));
        }
        return input;
    }

    /** @return the tree file a caller's input names, read and judged by {@link #fileInput} */
    private static DatabaseRestores.@NonNull OutsideDump treeFile(@NonNull FileInput input) {
        FileRoot root = input.app() != null ? FileRoot.app(Integer.parseInt(input.app()))
            : FileRoot.site(Integer.parseInt(Objects.requireNonNull(input.site())));
        return new DatabaseRestores.OutsideDump.TreeFile(root, Objects.requireNonNull(input.path()));
    }

    /** @return a record entry's value as text, null when left out or blank */
    private static @Nullable String text(@Nullable Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }

    /**
     * Restore into a new database: creative, so confirmed without a typed phrase, saying where it lands asked nothing;
     * the run opens the new database.
     */
    private static @NonNull PanelAction<Row> restoreToNew() {
        Microcopy verb = HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_new");
        ConfirmationSpec confirm = ConfirmationSpec.verb(verb,
            HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_new_confirm"), ActionStyle.DEFAULT);
        return PanelAction.<Row, Integer>placesRun(RESTORE_TO_NEW, ActionPlacement.ROW)
            .label(verb)
            .icon(Icon.of("clone"))
            .inlineInRow(false)
            .confirmation(confirm)
            .dynamicConfirmation(dump -> {
                DatabaseRestores.Landing landing = DatabaseRestores.landingsOf(List.of(dump), null).getFirst();
                return landing == null ? confirm : confirm.withBody(HohenheimMicrocopy.DATABASE_DUMP
                    .of("dump_restore_new_confirm_lands").withArg("where", landing.words()));
            })
            .build();
    }

    /** Restore in place: destructive, and its confirmation names the fresh backup taken first. */
    private static @NonNull PanelAction<Row> restoreInPlace() {
        Microcopy verb = HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_in_place");
        ConfirmationSpec confirm = ConfirmationSpec.verb(verb,
            HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_in_place_confirm_generic"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Integer>placesRun(RESTORE_IN_PLACE, ActionPlacement.ROW)
            .label(verb)
            .icon(Icon.of("clock-rotate-left"))
            .style(ActionStyle.DESTRUCTIVE)
            .inlineInRow(false)
            .confirmation(confirm)
            .dynamicConfirmation(dump -> confirm.withBody(HohenheimMicrocopy.DATABASE_DUMP.of(
                    "dump_restore_in_place_confirm")
                .withArg("name", PageShownNames.ofDump(dump))
                .withArg("at", taken(dump))))
            .build();
    }
}
