package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.BlastDrySerializers;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CheckedRefusal;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.edit.FieldFormEntryDefaults;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.JsonValue;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Proposal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageFact;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageOwner;
import be.elevenways.zenit.server.storage.StorageReadings;
import be.elevenways.zenit.server.storage.StorageRoom;
import be.elevenways.zenit.server.storage.StorageTrial;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.server.storage.DeclaredStorage;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.zenit.widget.common.builtin.ItemListWidget;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.zenit.widget.common.data.WidgetItem;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The storages' parts (board FO128): the storage records an administrator reads on the Storages list
 * ({@link StorageListParts}) and their /manage twin a customer adds, tests, edits and deletes their own on, a storage's
 * page (where it is, its room, what uses it), and a live test, the storage's own check against its real destination,
 * never a form-level syntax check.
 *
 * AIDEV-NOTE: a save runs that same check first (the kind's trial) and a storage that fails it, or whose server
 * presents a key the settings do not pin yet, is not saved: the refusal says why, and for a key it names the
 * fingerprint to compare and pin. A name a mount of this server's settings holds is refused, so a record never
 * shadows one ({@link BackupStorages#of}). The list's failure line and room come from the storage layer's last
 * readings ({@link StorageReadings}), never a store dialled per render: a backup, a Test or a save reads them.
 *
 * AIDEV-NOTE: "Everyone may use it" ({@link BackupTargetModel#SHARED}) and "may reach a private address"
 * ({@link BackupTargetModel#PRIVATE_ADDRESSES_ALLOWED}) are an administrator's switches on the operator's form alone;
 * a customer's form has neither, and a tenant's storage is saved with both off whatever it held. A shared storage is
 * offered to every customer's pickers (TenantScopes.USABLE_STORAGES) and listed to them by name and kind alone
 * (StorageListParts), never opened. The page's Private address card shows the switch's state to an administrator;
 * the switch itself is the form's (no widget draws a record switch inside a card yet).
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
@BlastAutoLoad
public final class BackupTargetParts {

    /** Read by the autoload index, which loads the class and so runs the DRY registration below at boot. */
    public static final Object LOADED = new Object();

    private static final SubjectType<Row> SUBJECT = SubjectType.record(BackupTargetModel.REF);

    /** The argument carrying a storage's settings, in its kind's shape. */
    public static final String SETTINGS = "settings";

    /**
     * The storage area of this server a folder storage is put on, by its name or mount point as volume_set names one:
     * backup_target_set's create takes it by either, the administrator's form as a choice of the areas by mount point.
     *
     * AIDEV-NOTE: on the form it is a Select over this form-only field, which no column of the storage backs: the
     * save hook declaring it (zenit-cms RowBuilder#beforeSave(Set, ..)) turns the choice into the kind and the folder
     * (AreaStorages.putOn), and the reads supply it back from the folder (AreaStorages.putOnRoot). While it holds an
     * area the kind and its settings are not asked: the folder is Hohenheim's to make.
     */
    static final StringField AREA = StringField.builder(AreaStorages.AREA)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("backup_target_area")).build();

    /** The administrator's choice of the area: every area of this server, one that cannot hold it saying why. */
    private static final Select<String> AREA_CHOICE = Select.of(AREA)
        .options(OptionSource.dynamic(context -> AreaStorages.choices(context.record() instanceof Row storage
            ? storage.get(BackupTargetModel.ID) : null)))
        .presentation(Select.Presentation.CARDS).clearable(true)
        .contextHelp(context -> HohenheimMicrocopy.HELP.of("backup_target_area_choice"))
        .build();

    /** The list's columns no field backs. */
    static final String WHERE_COLUMN = "where";
    static final String WHERE_DETAIL_COLUMN = "where_detail";
    static final String ADDED_BY_COLUMN = "added_by";
    static final String USED_BY_COLUMN = "used_by";
    static final String ROOM_COLUMN = "room_left";
    static final String ADDED_BY_DETAIL_COLUMN = "added_by_detail";
    /** The line under a storage's name (FO144 1): why its checks fail while they do, else its kind. */
    static final String NAME_DETAIL_COLUMN = "name_detail";
    /** When the newest complete backup of an app or a database's dump went to it (FO144 1). */
    static final String LAST_BACKUP_COLUMN = "last_backup";

    /** The computed columns of a storage's row, in the order both lists draw them. */
    static final List<String> COMPUTED_COLUMNS = List.of(NAME_DETAIL_COLUMN, WHERE_COLUMN, WHERE_DETAIL_COLUMN,
        ADDED_BY_COLUMN, ADDED_BY_DETAIL_COLUMN, USED_BY_COLUMN, LAST_BACKUP_COLUMN, ROOM_COLUMN);

    /**
     * The administrator's form: every kind the registry holds as a card (kindCards, FO144 2a), then, for a folder, the
     * area of this server it goes on, and the kind's settings while no area is chosen (a folder typed among them).
     *
     * AIDEV-NOTE: the area is asked for a folder only, and the settings while it holds none: an area the person chose
     * before switching to another kind is hidden, which counts as none (zenit FormCondition#selectorShown), so that
     * kind's settings are asked and the create judges no area (an inactive entry is left out of the save).
     */
    private static final FormSpec ADMIN_FORM = FormSpec.builder()
        .createTitle(HohenheimMicrocopy.BACKUP_TARGET.of("add_storage"))
        .add(BackupTargetModel.NAME)
        .add(Select.of(BackupTargetModel.KIND).options(OptionSource.supplied(() -> kindCards(false)))
            .presentation(Select.Presentation.CARDS).build())
        .add(AREA_CHOICE)
        .add(Nested.of(BackupTargetModel.SETTINGS).schemaFrom(BackupTargetModel.KIND.getName()).unheaded().build())
        .add(BackupTargetModel.SHARED)
        .add(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED)
        .showWhen(AreaStorages.AREA, BackupTargetModel.KIND.getName(), LocalFolderStorageKind.ID.toString())
        .showWhenEmpty(BackupTargetModel.SETTINGS.getName(), AreaStorages.AREA)
        .build();

    /** A customer's form: only the kinds a tenant may declare, as the same cards as the administrator's. */
    private static final FormSpec MANAGE_FORM = FormSpec.builder()
        .createTitle(HohenheimMicrocopy.BACKUP_TARGET.of("add_storage"))
        .add(BackupTargetModel.NAME)
        .add(Select.of(BackupTargetModel.KIND).options(OptionSource.supplied(() -> kindCards(true)))
            .presentation(Select.Presentation.CARDS).build())
        .add(Nested.of(BackupTargetModel.SETTINGS).schemaFrom(BackupTargetModel.KIND.getName()).unheaded().build())
        .build();

    /** The add and edit form's Test on the administrator's page: the save's own check, saving nothing. */
    public static final Operation<Void, OperationInput.Values, Tried> TRY = tryOn("try_backup_target", ADMIN_FORM);

    /** The same Test on a customer's page, over their form. */
    public static final Operation<Void, OperationInput.Values, Tried> TRY_MANAGED =
        tryOn("try_managed_backup_target", MANAGE_FORM);

    /**
     * What a form's Test found (FO144 2a, 2b): for a kind whose check names its steps, those steps, the failed one
     * last; for any other, where it wrote its small file, a failure being refused in words instead.
     *
     * @param where        where the Test wrote and read back, null for a check naming its steps
     * @param steps        what the check found, in its order; empty for a kind naming none
     * @param wroteNothing whether the check wrote nothing (a Borg repository's reads with no lock and writes nothing)
     */
    public record Tried(@Nullable String where, @NonNull List<StorageCheck.Step> steps, boolean wroteNothing) {
        public Tried {
            steps = List.copyOf(steps);
        }
    }

    /** Runs the storage's check against its real destination, and reads its room. */
    public static final Operation<Row, Void, TestOutcome> TEST =
        Operation.declare(HohenheimIds.id("test_backup_target"))
            .happened(OperationSentences.of("test_backup_target"))
            .label(HohenheimMicrocopy.BACKUP_TARGET.of("test_connection"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("test_backup_target_description"))
            .icon(Icon.of("plug-circle-check"))
            .one(SUBJECT)
            .verb(HohenheimVerbs.TEST)
            .gate(OperationGate.open())
            .result(TestOutcome.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Removes a storage its manager holds; refused while anything uses it (BackupTargetModel's removal hook). */
    public static final Operation<Row, Void, Integer> DELETE =
        Operation.declare(HohenheimIds.id("delete_backup_target"))
            .happened(OperationSentences.of("delete_backup_target"))
            .label(CmsMicrocopy.of("delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_backup_target_description"))
            .icon(Icon.TRASH)
            .one(SUBJECT)
            .verb(OperationVerb.DELETE)
            .gate(OperationGate.open().subjectCapability(HohenheimCapabilities.MANAGE))
            .result(Integer.class)
            .facts(OperationFact.DESTRUCTIVE)
            .command(CmsCommands.TRANSACTIONAL)
            .register();

    /**
     * One health check's outcome.
     *
     * @param name    the storage's name
     * @param failure the stored problem category, null when it passed
     * @param detail  the check's own reason, redacted, for an operator only; null when it passed or was not kept
     */
    public record TestOutcome(@Nullable String name, @Nullable String failure, @Nullable String detail) {
        /** A receipt from before 2026-12-12 carried the check's own reason as its failure: it is the detail. */
        private static @NonNull TestOutcome read(@Nullable String name, @Nullable String failure,
                                                 @Nullable String detail) {
            if (failure == null) return new TestOutcome(name, null, null);
            Microcopy words = StoredRefusalWords.read(failure);
            boolean legacy = detail == null && (words == null || words.isLiteral());
            return failed(name, new TestOutcome(name, failure, null).problem(), legacy ? failure : detail);
        }

        public @NonNull Microcopy problem() {
            return Objects.requireNonNullElseGet(BackupStorages.knownProblem(StoredRefusalWords.read(failure)),
                BackupStorages::unavailable);
        }

        /** @return the problem as this reader may read it: with the check's own reason for an operator */
        public @NonNull Microcopy shown(boolean operator) {
            return operator && this.detail != null
                ? Microcopy.concat(problem(), Microcopy.literal(" (" + this.detail + ")")) : problem();
        }

        private static @NonNull TestOutcome failed(@Nullable String name, @NonNull Microcopy problem,
                                                   @Nullable String detail) {
            Microcopy redacted = detail == null ? null
                : ConsoleRedaction.redactWords(Microcopy.literal(detail), ConsoleRedaction.Secrets.NONE);
            return new TestOutcome(name, ConsoleRedaction.storedLine(problem, ConsoleRedaction.Secrets.NONE,
                BackupStorages.unavailable()), redacted == null ? null : redacted.key());
        }
    }

    /**
     * A storage's create and change through this resource's form: its name, its kind by its word and its kind's
     * settings as one map, so a kind a module adds is written with no change here.
     */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("backup_target", BackupTargetModel.MODEL_ID,
            SUBJECT, BackupTargetModel.ID, HohenheimSlugs.BACKUP_TARGETS)
        .settings(List.of(BackupTargetModel.NAME, BackupTargetModel.SHARED,
            BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED))
        // A caller names the kind by its plain word (storage_s3, storage_sftp); the stored key carries the namespace. Its
        // help is the argument's alone: the form shows the kinds as cards and says nothing beside them (FO128).
        .setting("kind", BackupTargetModel.KIND, HohenheimMicrocopy.HELP.of("backup_target_kind"))
        // One object in the kind's own shape, judged by that kind when the record is written: an open object here,
        // since its shape follows the kind the same call names.
        .setting(JsonValue.of(SETTINGS).schema(Map.of("type", "object"))
            .help(HohenheimMicrocopy.HELP.of("backup_target_settings")).build(), BackupTargetModel.SETTINGS)
        // A folder on a storage area of this server, by the area's name: the kind and folder follow from it.
        .fillsOnCreate(List.of(Plain.of(AREA)), BackupTargetParts::onArea)
        // A Borg storage's save reaches its repository's server before the write's transaction (BackupTargetSaves),
        // which an enclosing transactional command would hold open.
        .createsOutsideTransaction().changesAs(CmsCommands.EXTERNAL)
        .build();

    static {
        // The test is a command operation: its outcome is stored as the receipt, so it must serialize, or the
        // invoke fails after the check ran and the operator reads a generic "action failed".
        BlastDrySerializers.addCustomRegistration(registry -> {
            registry.registerSerializer(TestOutcome.class, (outcome, context) -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("name", outcome.name());
                map.put("failure", outcome.failure());
                map.put("detail", outcome.detail());
                return map;
            });
            registry.registerReviver(TestOutcome.class,
                (data, context) -> TestOutcome.read(data.getString("name"), data.getString("failure"),
                    data.getString("detail")));
        });
        OperationHandlers.attach(TEST).handle(call -> {
            Row target = call.subject();
            String name = target.get(BackupTargetModel.NAME);
            // A Borg storage whose server lacks the image starts the run that prepares it and is refused in words
            // naming that run, testing nothing: never a failure of the storage.
            requirePreparedToTest(target, call.subjectAccess());
            StorageCheck check;
            StorageAdapter storage = null;
            try {
                StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(target));
                if (kind != null && !kind.keepsFiles()) {
                    // A storage keeping no files is never mounted (HohenheimStorages.find): its check is its kind's
                    // trial, which judges its address by its reach as a save does.
                    check = StorageKinds.trial(HohenheimStorages.declarationOf(target)).check();
                    StorageReadings.recordCheck(name, check);
                } else {
                    storage = BackupStorages.of(target);
                    check = StorageReadings.check(storage);
                }
            } catch (RuntimeException unusable) {
                return TestOutcome.failed(name, BackupStorages.unavailable(), HohenheimViolations.reasonOf(unusable));
            }
            if (!check.isUsable()) {
                return TestOutcome.failed(name, Objects.requireNonNull(check.problem()).copy(), check.diagnostic());
            }
            if (storage == null) {
                return new TestOutcome(name, null, null);
            }
            try {
                // The room the storage's page and the list show next; a store that passed its check but cannot
                // tell its room now keeps the last room it told.
                StorageReadings.room(storage);
            } catch (RuntimeException unread) {
                Blast.log("STORAGE: the room of", name, "could not be read:", unread.getMessage());
            }
            return new TestOutcome(name, null, null);
        });
        OperationHandlers.attach(DELETE)
            // Offered dead with what uses it: one grouped read for the whole page of storages.
            .availability(Availability.batch((storages, access) -> inUse(storages)))
            .handle(call -> {
                Models.get(BackupTargetModel.class).delete(call.subject());
                StorageReadings.forget(String.valueOf((Object) call.subject().get(BackupTargetModel.NAME)));
                return 1;
            });
        for (Operation<Void, OperationInput.Values, Tried> trying : List.of(TRY, TRY_MANAGED)) {
            OperationHandlers.attach(trying).handle(call -> {
                OperationInput.Values values = Objects.requireNonNull(call.input(), "a Test takes the form");
                Row row = Models.get(BackupTargetModel.class).createEmptyRow();
                row.set(BackupTargetModel.NAME, values.get(BackupTargetModel.NAME));
                row.set(BackupTargetModel.KIND, values.get(BackupTargetModel.KIND));
                row.set(BackupTargetModel.SETTINGS, revealed(RawValues.map(values.get(SETTINGS))));
                // The operator's switch letting it reach a private address is part of what is tested: without it a
                // storage on a private network was refused at Test whatever the form said.
                if (trying == TRY && Boolean.TRUE.equals(values.get(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED))) {
                    row.set(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED, true);
                }
                // An area chosen on the operator's form: the folder its save makes there, made by its Test too, so
                // the Test checks the very folder the save writes to (an S3 Test writes a small file there likewise).
                Object area = trying == TRY ? values.get(AreaStorages.AREA) : null;
                if (area != null && !String.valueOf(area).isBlank()) {
                    AreaStorages.putOn(row, String.valueOf(area));
                }
                AreaStorages.requireThere(row);
                DeclaredStorage declaration = HohenheimStorages.declarationOf(row,
                    HohenheimStorages.ownerOfCreator(call.access()));
                AccessContext access = Objects.requireNonNull(call.access(), "a Test has its caller");
                BackupTargetSaves.requirePrepared(declaration, access);
                StorageTrial trial = StorageKinds.trial(declaration);
                // A check naming its steps answers them, the failed one included: the form lists what it looked at.
                // A server key still to confirm is asked first, as the save asks it.
                if (trial.question() == null && !trial.check().steps().isEmpty()) {
                    return new Tried(null, trial.check().steps(), BorgStorageKind.ID.equals(declaration.kind()));
                }
                refuseUnfit(declaration, trial);
                List<StorageFact> listed = new ArrayList<>();
                for (StorageFact fact : StorageKinds.facts(declaration)) {
                    if (fact.listed() != null) {
                        listed.add(fact);
                    }
                }
                String detail = place(listed, access, false);
                return new Tried(detail != null ? detail : Objects.requireNonNullElse(place(listed, access, true),
                    declaration.name()), List.of(), false);
            });
        }
    }

    private BackupTargetParts() {
    }

    /**
     * Refuses the Test of a saved Borg storage while its helpers' server has no Borg image, naming the run that
     * prepares it; any other storage, or one whose settings cannot be read (its Test says why), passes.
     */
    private static void requirePreparedToTest(@NonNull Row target, @NonNull AccessContext asking) {
        DeclaredStorage declaration;
        try {
            declaration = HohenheimStorages.declarationOf(target);
        } catch (RuntimeException unreadable) {
            return;
        }
        BackupTargetSaves.requirePrepared(declaration, asking);
    }

    /**
     * @return the administrator's storage records: their form, page and actions; the Storages list over them and the
     *         settings' storages is {@link StorageListParts#admin}, which their records stand under
     */
    public static @NonNull PanelResource<Row> admin() {
        return base(HohenheimIds.id("backup_target"), ADMIN_FORM, TRY)
            .showInNav(false)
            .standsUnder(HohenheimSlugs.STORAGES)
            .opensInstead(opensStorages(HohenheimSlugs.ADMIN))
            .writes(ResourceMutations.rows().createAroundOutside(BackupTargetSaves::around)
                .updateAround(BackupTargetSaves::around).delete(DELETE)
                // The area chosen becomes the kind and the folder before the save's own check judges them; what can
                // be refused without the folder is judged first, so a refused save makes none on the area.
                .beforeSave(Set.of(AreaStorages.AREA), save -> {
                    Object area = save.values().get(AreaStorages.AREA);
                    if (area != null && !String.valueOf(area).isBlank()
                            && !String.valueOf(area).equals(AreaStorages.putOnRoot(save.row()))) {
                        judgeName(save.row());
                        AreaStorages.putOn(save.row(), String.valueOf(area));
                    }
                    judgeBeforeSave(save.row(), save.isCreate()
                        ? HohenheimStorages.ownerOfCreator(save.access()) : HohenheimStorages.ownerOf(save.row()));
                })
                // A Borg repository saved is read whole once the save stands: a fresh Hohenheim given only its address
                // and passphrase finds every backup it holds as a row to restore from (design BG0 5, "Test reads it").
                .afterSave(save -> {
                    if (BorgBackups.isBorg(save.row()) && save.key() != null) {
                        int storageId = Integer.parseInt(String.valueOf(save.key()));
                        Models.get(BackupTargetModel.class).getResolvedDatasource()
                            .afterCommit(() -> BorgBackups.readQuietly(storageId));
                    }
                })
                .build())
            .tabs(ResourceTabs.<Row>of(List.of(overview())).withHistory().withContributions())
            .build();
    }

    /**
     * @return the /manage twin: the storages the customer added, through a form offering only the kinds a tenant may
     *         declare; the creator's manage grant IS the ownership, as for a tenant's git connection
     */
    public static @NonNull PanelResource<Row> manage() {
        return ManageTwin.reached(base(ManageTwin.id("backup_target"), MANAGE_FORM, TRY_MANAGED),
                TenantScopes.MANAGED_STORAGES,
                ResourceTabs.<Row>of(List.of(overview())).withContributions())
            .standsUnder(HohenheimSlugs.STORAGES)
            .opensInstead(opensStorages(HohenheimSlugs.MANAGE))
            .writes(ResourceMutations.rows().createAroundOutside(BackupTargetSaves::around)
                .updateAround(BackupTargetSaves::around).delete(DELETE)
                .beforeSave(save -> judgeBeforeSave(save.row(), save.isCreate()
                    ? HohenheimStorages.ownerOfCreator(save.access()) : HohenheimStorages.ownerOf(save.row())))
                .afterSave(save -> {
                    if (save.isCreate()) {
                        HohenheimAccess.grantCreatorManage(BackupTargetModel.MODEL_ID,
                            Integer.parseInt(String.valueOf(save.key())), save.access());
                    }
                })
                .build())
            .build();
    }

    /**
     * The records' own address opens the panel's one Storages list ({@link StorageListParts}), which lists these
     * records: a second list here would draw them without the settings' storages and with Edit behind each row's
     * menu (a list's synthesized Edit never stands in its row), where the Storages list draws Test, then Edit.
     * AIDEV-NOTE: the Storages list opens for every reader the records' list admits (neither declares listOpens).
     */
    private static @NonNull Function<AccessContext, @Nullable RouteTarget> opensStorages(@NonNull String panelSlug) {
        return access -> CmsRoutes.list(panelSlug, HohenheimSlugs.STORAGES);
    }

    /** The parts both twins share: identity, the list as drawn and its page read, the form and the test. */
    private static PanelResource.@NonNull Builder<Row> base(@NonNull Identifier id, @NonNull FormSpec form,
                                                           @NonNull Operation<Void, OperationInput.Values,
                                                               Tried> trying) {
        TableSpec<Row> table = table(BackupTargetModel.NAME);
        ResourceList.Builder<Row> list = ResourceList.rows(table).chrome(LIST_CHROME)
            .emptyDescription(HohenheimMicrocopy.BACKUP_TARGET.of("empty"));
        // The one-record read of each computed column; a listed page answers from the page batch.
        for (String column : COMPUTED_COLUMNS) {
            ColumnSpec spec = Objects.requireNonNull(table.column(column), column);
            list.computed(spec, (storage, request) -> cells(List.of(storage), request.access()).cell(storage, spec));
        }
        return PanelResource.builder(id, HohenheimSlugs.BACKUP_TARGETS, SUBJECT)
            .label(HohenheimMicrocopy.BACKUP_TARGET.of("plural"))
            .recordLabel(HohenheimMicrocopy.BACKUP_TARGET.of("singular"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.BACKUP_TARGET))
            .icon(Icon.of("box-archive"))
            .reads(ResourceReads.rows().pageBatch(BackupTargetParts::cells).mapValues(BackupTargetParts::readable))
            .list(list.build())
            // FO144 3a: what it is and who added it beside the title, then Test, Edit and Delete in the heading as
            // secondary buttons in words alone; Delete stands there dead with what uses the storage, its confirmation
            // kept.
            .form(ResourceForm.<Row>of(form).landingTab(RecordOverview.SLUG).savesAtFootOnly().editInHeading()
                .headingInWords().actionsInHeading(DELETE.id())
                .lead((storage, access) -> storage.get(BackupTargetModel.ID) == null ? null
                    : new RecordLead(added(storage, access), null))
                .notice((storage, access) -> noticeOf(storage)).build())
            .actions(List.of(PanelAction.<Row, TestOutcome>places(TEST, ActionPlacement.ROW,
                    (request, outcome) -> testWords(Objects.requireNonNull(outcome, "a test answers")))
                .label(HohenheimMicrocopy.BACKUP_TARGET.of("test_connection"))
                .icon(Icon.of("plug-circle-check"))
                .build(),
                StorageLook.action(),
                PanelAction.<Row, Tried>places(trying, ActionPlacement.FORM,
                    (request, tried) -> triedWords(Objects.requireNonNull(tried, "a Test answers")))
                .label(HohenheimMicrocopy.BACKUP_TARGET.of("test_connection"))
                .build()));
    }

    /**
     * The chrome both storage lists draw (FO144 1): a row's Test and Edit are words in its lane, as the board's
     * reading list draws them, so at 1280 px the table holds every column and Where alone gives way; on a phone
     * the rows stack as cards with the words kept.
     */
    static final ListChrome LIST_CHROME = ListChrome.MINIMAL.withRowActionKept(true).withRowActionsWorded(true);

    /**
     * @param name the field of the table's first column, its second line the {@link #NAME_DETAIL_COLUMN}
     * @return the storages' table as FO144 screen 1 draws it: the name with its kind under it, where (its detail under
     *         it), added by, used by, last backup and room; no cell a reader needs is cut at the board's width
     */
    static <T> @NonNull TableSpec<T> table(@NonNull Field<?, ?> name) {
        return TableSpec.<T>builder()
            // The kind under the name stands whole ("Folder on this server"), up to the 28 characters a second line
            // counts. Where fills the room the others leave, at least a path's floor; who added a storage, what uses
            // it and its room take two lines rather than pushing it (FO144 1, a 935 px card beside the sidebar).
            .column(ColumnSpec.fromField(name).subtext(NAME_DETAIL_COLUMN).subtextCounts().build())
            .column(ColumnSpec.virtual(NAME_DETAIL_COLUMN, HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind")).hidden()
                .build())
            // The address as typed: whole on one line where it fits, else on two broken at a separator, a long one
            // shortened in its middle (its end tells storages apart), whole on its hover and its copy chip.
            .column(ColumnSpec.virtual(WHERE_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_where"))
                .subtext(WHERE_DETAIL_COLUMN).fills().path().copyable().build())
            .column(ColumnSpec.virtual(WHERE_DETAIL_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_where"))
                .hidden().build())
            .column(ColumnSpec.virtual(ADDED_BY_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_added_by"))
                .subtext(ADDED_BY_DETAIL_COLUMN).wraps().build())
            .column(ColumnSpec.virtual(ADDED_BY_DETAIL_COLUMN,
                HohenheimMicrocopy.BACKUP_TARGET.of("column_added_by")).hidden().build())
            .column(ColumnSpec.virtual(USED_BY_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_used_by"))
                .wraps().build())
            .column(ColumnSpec.virtual(LAST_BACKUP_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_last_backup"))
                .dateTime().dateStyle(ColumnSpec.DateStyle.RECENT_AT).build())
            .column(ColumnSpec.virtual(ROOM_COLUMN, HohenheimMicrocopy.BACKUP_TARGET.of("column_room_left"))
                .wraps().build())
            // Test and Edit side by side in a record's row, as drawn; never behind its menu. An empty cell stands
            // empty, as the board leaves a Room or Last backup nobody can say: never "None".
            .inlineRowActions(2)
            .blankWhenEmpty()
            .build();
    }

    /**
     * @return a form Test's answer: a check naming its steps lists them under when it ran (FO144 2a, 2b), worked
     *         unless one failed; any other says where it wrote, read back and removed its small file
     */
    private static CmsActionResult.@NonNull Toast triedWords(@NonNull Tried tried) {
        if (tried.steps().isEmpty()) {
            return CmsActionResult.successToast(HohenheimMicrocopy.BACKUP_TARGET.of("try_ok")
                    .withArg("where", Objects.requireNonNull(tried.where(), "a Test naming no steps says where"))
                    .withArg("at", Now.instant()))
                .withTitle(HohenheimMicrocopy.BACKUP_TARGET.of("try_ok_title"));
        }
        Microcopy title = HohenheimMicrocopy.BACKUP_TARGET.of(tried.wroteNothing() ? "tested_at_nothing_written"
            : "tested_at").withArg("at", Now.instant());
        return checkedWords(title, tried.steps());
    }

    /**
     * Refuses a Borg storage's Save its repository answered otherwise than at the Test (FO144 2b): the Save's own
     * check under when it ran again, said at the form's foot as the Test says its own; a check naming no steps in its
     * words alone.
     *
     * @throws Violations the Save's refusal: its checks said at the form's foot (CheckedRefusal), the one that
     *                    stopped it last; a check naming no steps in its words alone
     */
    static void refuseSavedAgain(@NonNull DeclaredStorage declaration, BorgStorageKind.@NonNull Settled settled) {
        StorageCheck refused = Objects.requireNonNull(settled.refused(), "a refused Save names its check");
        if (refused.steps().isEmpty()) {
            refuseUnfit(declaration, new StorageTrial(refused, null));
            return;
        }
        // Nothing was written is said only where the Save established it (an occupied folder refuses before init).
        // A lane drawing no foot (a tool) reads the refusal as before, in the check's words.
        CmsActionResult.Toast checks = checkedWords(HohenheimMicrocopy.BACKUP_TARGET.of(settled.wroteNothing()
            ? "tested_again_at_nothing_written" : "tested_again_at").withArg("at", Now.instant()), refused.steps());
        throw CheckedRefusal.of(new CmsActionResult.Toast(unusable(declaration, refused), checks.level(),
            checks.secretArgNames(), checks.title(), checks.checks()));
    }

    /** @return a check's steps as a toast listing them under its title, worked unless one failed */
    private static CmsActionResult.@NonNull Toast checkedWords(@NonNull Microcopy title,
                                                               @NonNull List<StorageCheck.Step> steps) {
        List<CmsActionResult.Toast.Check> checks = new ArrayList<>(steps.size());
        StorageCheck.Step failed = null;
        for (StorageCheck.Step step : steps) {
            checks.add(new CmsActionResult.Toast.Check(step.words(), step.detail(), step.passed()));
            if (!step.passed() && failed == null) {
                failed = step;
            }
        }
        // A flashed toast reads its message alone: the title when all held, else the check that did not.
        return (failed == null ? CmsActionResult.successToast(title) : CmsActionResult.errorToast(failed.words()))
            .withTitle(title).withChecks(checks);
    }

    /** @return the Test of a storage's form as it stands, over {@code form}: the save's check, writing nothing */
    private static @NonNull Operation<Void, OperationInput.Values, Tried> tryOn(@NonNull String name,
                                                                                  @NonNull FormSpec form) {
        return Operation.declare(HohenheimIds.id(name))
            // Both twins' Tests are one deed in the history: a storage's settings tried before a save.
            .happened(OperationSentences.of("try_backup_target"))
            .label(HohenheimMicrocopy.BACKUP_TARGET.of("test_connection"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("test_backup_target_description"))
            .noSubject()
            .gate(OperationGate.open())
            .input(OperationInput.derived(form))
            .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
            // The form foot's Test of settings not saved yet; an assistant's backup_target_set runs this same trial
            // before it saves and refuses a failing storage with why, and test code=BT.. tests a saved one.
            .notForAssistants("backup_target_set runs this trial before it saves; test tests a saved storage")
            .result(Tried.class)
            .register();
    }

    /** @return the settings with each secret the form holds as its value, as a kind reads them */
    static @NonNull Map<String, Object> revealed(@NonNull Map<String, Object> settings) {
        Map<String, Object> revealed = new LinkedHashMap<>();
        settings.forEach((key, value) -> revealed.put(key, value instanceof Secret secret ? secret.reveal() : value));
        return revealed;
    }

    /**
     * @return the record's values with its settings as every reader shows them
     *         ({@link HohenheimStorages#readableSettings}), the stored ones untouched when they already are, and the
     *         area it was put on, which no column holds
     */
    private static @NonNull Map<String, Object> readable(@NonNull Row storage, @NonNull Map<String, Object> values) {
        Map<String, Object> stored = RawValues.map(storage.get(BackupTargetModel.SETTINGS));
        Map<String, Object> shown = HohenheimStorages.readableSettings(storage);
        String area = AreaStorages.putOnRoot(storage);
        if (shown.equals(stored) && area == null) {
            return values;
        }
        Map<String, Object> mapped = new LinkedHashMap<>(values);
        mapped.put(BackupTargetModel.SETTINGS.getName(), shown);
        if (area != null) {
            mapped.put(AreaStorages.AREA, area);
        }
        return mapped;
    }

    /**
     * @return what a storage's form says above it: that an SSH-era storage follows its server, or that one on a
     *         further storage area stays there; null for any other storage
     */
    private static @Nullable Microcopy noticeOf(@NonNull Row storage) {
        String host = HohenheimStorages.hostRecordOf(storage);
        if (host != null) {
            return HohenheimMicrocopy.BACKUP_TARGET.of("follows_host_notice").withArg("host", host);
        }
        StorageAreas.Area area = storage.get(BackupTargetModel.ID) == null ? null : AreaStorages.areaOf(storage);
        return area == null || area.first() ? null
            : HohenheimMicrocopy.BACKUP_TARGET.of("area_notice").withArg("area", area.words());
    }

    /**
     * Puts a storage a create names an area for on that area of this server (AreaStorages.putOn), its folder made
     * there inside the create's command.
     *
     * @return the kind and the folder that follow from the area, written beside the call's own settings; nothing for a
     *         create naming no area
     */
    private static @NonNull Map<String, Object> onArea(OperationInput.@NonNull Values input, @NonNull Set<String> sent,
                                                       @Nullable Object parentKey, @NonNull AccessContext caller) {
        Object area = input.get(AreaStorages.AREA);
        if (!sent.contains(AreaStorages.AREA) || area == null || String.valueOf(area).isBlank()) {
            return Map.of();
        }
        // The call's own kind and folder, judged against the area: another kind or another folder is refused.
        Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
        storage.set(BackupTargetModel.NAME, String.valueOf(input.get(BackupTargetModel.NAME.getName())));
        Object kind = input.get(BackupTargetModel.KIND.getName());
        if (kind != null && !LocalFolderStorageKind.ID.getPath().equals(String.valueOf(kind))) {
            storage.set(BackupTargetModel.KIND, String.valueOf(kind));
        } else if (input.get(SETTINGS) != null) {
            storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
            storage.set(BackupTargetModel.SETTINGS, RawValues.map(input.get(SETTINGS)));
        }
        // Its name judged before the folder is made, so a create refused for it makes none on the area.
        judgeName(storage);
        AreaStorages.putOn(storage, String.valueOf(area));
        Map<String, Object> filled = new LinkedHashMap<>();
        filled.put(BackupTargetModel.KIND.getName(), storage.get(BackupTargetModel.KIND));
        filled.put(BackupTargetModel.SETTINGS.getName(), storage.get(BackupTargetModel.SETTINGS));
        return filled;
    }

    /**
     * Refuses saving a storage whose name a settings mount or another storage holds, or that its kind's trial finds
     * unusable or asks a confirmation of: the check a Test runs, before anything is written. A tenant's storage is
     * saved with the operator's two switches off, so neither its reach nor who sees it can widen.
     *
     * @throws Violations naming the name, the problem or the fingerprint to pin
     */
    public static void judgeBeforeSave(@NonNull Row row, @NonNull StorageOwner owner) {
        HohenheimStorages.keepHostRecordLink(row);
        judgeName(row);
        String name = String.valueOf((Object) row.get(BackupTargetModel.NAME));
        HohenheimStorages.keepSwitchesOperators(row, owner);
        // A folder kept on a storage area stays there (its backups would not move), and a typed folder on one is the
        // area's: there, or refused, before its trial makes it.
        AreaStorages.requireStays(row);
        AreaStorages.requireThere(row);
        DeclaredStorage declaration = HohenheimStorages.declarationOf(row, owner);
        // The trial (and a Borg storage's repository) reached its server before this transaction: what it settled is
        // kept here, and nothing else is asked of it.
        if (BackupTargetSaves.checkedBefore(row, declaration)) {
            return;
        }
        StorageTrial trial = StorageKinds.trial(declaration);
        if (row.get(BackupTargetModel.ID) != null) {
            // A saved storage's check is what its list line says next, a failed save's included.
            StorageReadings.recordCheck(name, trial.check());
        }
        refuseUnfit(declaration, trial);
    }

    /**
     * Refuses a storage whose name a settings mount or another storage holds.
     *
     * @throws Violations {@code backup_target_name_taken} or {@code backup_target_name_exists}
     */
    static void judgeName(@NonNull Row row) {
        String name = String.valueOf((Object) row.get(BackupTargetModel.NAME));
        if (Storages.has(name)) {
            throw Violations.ofField(BackupTargetModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("backup_target_name_taken").withArg("name", name));
        }
        // The unique index (backup_targets_name_unique) refuses it too, but as a database error in no one's words.
        Row named = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
        if (named != null && !Objects.equals(named.get(BackupTargetModel.ID), row.get(BackupTargetModel.ID))) {
            throw Violations.ofField(BackupTargetModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("backup_target_name_exists").withArg("name", name));
        }
    }

    /**
     * Refuses a storage its kind's trial asks a confirmation of, proposing the value its server presented for the
     * settings entry the kind names (a form offers the button saving it), or finds unusable.
     *
     * @throws Violations the proposal, or the problem in the trial's words
     */
    static void refuseUnfit(@NonNull DeclaredStorage declaration, @NonNull StorageTrial trial) {
        StorageTrial.Question question = trial.question();
        if (question != null) {
            String entry = question.asked().entry();
            StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(declaration.kind());
            Field<?, ?> field = kind == null ? null : kind.getSchema().getField(entry);
            // The question names what the server presented: an assistant's tool answer carries the question alone,
            // and confirms by sending that value back in the entry.
            throw Violations.proposing(entry, new Proposal(SETTINGS + "." + entry, question.presented(),
                Microcopy.concat(List.of(question.asked().question(), Microcopy.literal(" " + question.presented()))),
                question.asked().help(), field == null ? null : FieldLabels.labelFor(field),
                question.asked().confirm()));
        }
        if (!trial.check().isUsable()) {
            throw Violations.ofForm(unusable(declaration, trial.check()));
        }
    }

    /**
     * @return a check's refusal in words: in the words of the step that failed, else in its problem's; the operator
     *         reads the check's own reason beside them, a tenant the words alone
     */
    private static @NonNull Microcopy unusable(@NonNull DeclaredStorage declaration, @NonNull StorageCheck check) {
        StorageCheck.Step failed = check.failedStep();
        Microcopy problem = failed == null ? Objects.requireNonNull(check.problem()).copy()
            : failed.detail() == null ? failed.words()
            : Microcopy.concat(List.of(failed.words(), Microcopy.literal(" "), failed.detail()));
        String diagnostic = WithheldFailure.showsDetail(RouteScope.currentConduit()) ? check.diagnostic() : null;
        Microcopy redacted = diagnostic == null ? null
            : ConsoleRedaction.redactWords(Microcopy.literal(diagnostic), ConsoleRedaction.Secrets.NONE);
        return HohenheimMicrocopy.VIOLATIONS.of("backup_target_unusable").withArg("name", declaration.name())
            .withArg("reason", redacted == null ? problem
                : Microcopy.concat(problem, Microcopy.literal(" (" + redacted.key() + ")")));
    }

    /**
     * The kinds as FO144 2a draws their cards: in the registry's words and order, no icon, and a description only on
     * a kind that keeps no files (a Borg repository), whose name alone does not say what it is for.
     *
     * AIDEV-NOTE: the kinds still declare their icons and descriptions (StorageKindInfo); this form alone leaves them
     * out, so another host's chooser of the same registry keeps them. A file store's card is its name.
     *
     * @param tenantsOnly whether to offer only the kinds a tenant may declare (the customer's form)
     */
    private static @NonNull List<FieldOption<String>> kindCards(boolean tenantsOnly) {
        List<FieldOption<String>> kinds = new ArrayList<>();
        for (FieldOption<String> option : FieldFormEntryDefaults.enumOptionSource(BackupTargetModel.KIND)
                .resolve(null)) {
            StorageKindInfo kind = option.value() == null ? null
                : StorageKindRegistry.REGISTRY.get(Identifier.tryParse(option.value()));
            if (kind != null && (!tenantsOnly || kind.tenantsMayDeclare())) {
                kinds.add(option.withIcon(null).withDescription(kind.keepsFiles() ? null : option.description()));
            }
        }
        return kinds;
    }

    /**
     * @return each storage's refusal of a delete while anything uses it, in the storages' order: what uses it is given
     *         another storage, the kept dumps of deleted databases are deleted (StorageUsage)
     */
    private static @NonNull List<@Nullable Microcopy> inUse(@NonNull List<? extends Row> storages) {
        Map<Integer, StorageUsage.Counts> usage = StorageUsage.of(List.copyOf(storages));
        List<Microcopy> reasons = new ArrayList<>(storages.size());
        for (Row storage : storages) {
            StorageUsage.Counts counts = usage.getOrDefault(storage.get(BackupTargetModel.ID),
                StorageUsage.Counts.NONE);
            Microcopy users = counts.usersWords();
            Microcopy kept = counts.deletedDumpsWords();
            reasons.add(kept == null
                ? users == null ? null : HohenheimMicrocopy.BACKUP_TARGET.of("in_use").withArg("used", users)
                : users == null ? HohenheimMicrocopy.BACKUP_TARGET.of("in_use_deleted_dumps").withArg("dumps", kept)
                : HohenheimMicrocopy.BACKUP_TARGET.of("in_use_and_deleted_dumps").withArg("used", users)
                    .withArg("dumps", kept));
        }
        return reasons;
    }

    /**
     * The list's computed cells for one page of storages, in a fixed number of reads: one for their owners' grants,
     * one for those owners' names, one for the names of who added them, {@link StorageUsage}'s, and two for the newest
     * complete backup and dump to each; the failure line and the room are the storage layer's last readings, read
     * from memory, a Borg repository's what its last whole read kept on it.
     */
    static @NonNull CellMapper<Row> cells(@NonNull List<Row> storages, @NonNull AccessContext access) {
        List<Object> ids = new ArrayList<>(storages.size());
        for (Row storage : storages) {
            ids.add(storage.get(BackupTargetModel.ID));
        }
        Map<String, Set<String>> owners = HohenheimAccess.manageSubjectsOfAll(BackupTargetModel.MODEL_ID, ids);
        List<String> subjects = new ArrayList<>();
        if (owners != null) {
            owners.values().forEach(subjects::addAll);
        }
        Map<String, String> labels = subjects.isEmpty() ? Map.of() : HohenheimAccess.subjectLabels(subjects);
        Set<String> mine = HohenheimAccess.creationOwnerSubjects(access);
        Map<Integer, StorageUsage.Counts> usage = StorageUsage.of(storages);
        Set<PrincipalRef> adders = new LinkedHashSet<>();
        for (Row storage : storages) {
            PrincipalRef by = BackupTargetModel.addedByOf(storage);
            if (by != null && !by.equals(access.principal().reference())) {
                adders.add(by);
            }
        }
        Map<PrincipalRef, String> adderNames = adders.isEmpty() ? Map.of() : HistoryText.principals(adders, access);
        Map<Object, List<StorageFact>> where = new HashMap<>();
        Map<Integer, Instant> lastBackups = lastBackups(ids);
        return (storage, column) -> {
            String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
            Object id = storage.get(BackupTargetModel.ID);
            return switch (column.name()) {
                case NAME_DETAIL_COLUMN -> {
                    String failing = failure(name, access);
                    StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
                    yield CellMapper.Computed.orEmpty(failing != null ? failing
                        : kind == null ? null : access.text(kind.getLabel()));
                }
                case LAST_BACKUP_COLUMN -> lastBackups.get(id);
                case WHERE_COLUMN -> CellMapper.Computed.orEmpty(place(where.computeIfAbsent(id,
                    ignored -> listedFacts(storage)), access, true));
                case WHERE_DETAIL_COLUMN -> CellMapper.Computed.orEmpty(place(where.computeIfAbsent(id,
                    ignored -> listedFacts(storage)), access, false));
                case ADDED_BY_COLUMN -> CellMapper.Computed.orEmpty(addedBy(storage, adderNames, owners == null
                    ? null : owners.get(String.valueOf(id)), labels, mine, access));
                case ADDED_BY_DETAIL_COLUMN -> CellMapper.Computed.orEmpty(
                    Boolean.TRUE.equals(storage.get(BackupTargetModel.SHARED))
                        ? access.text(HohenheimMicrocopy.BACKUP_TARGET.of("everyone_may_use")) : null);
                case USED_BY_COLUMN -> {
                    Microcopy words = usage.getOrDefault(id, StorageUsage.Counts.NONE).words();
                    yield CellMapper.Computed.orEmpty(words == null ? null : access.text(words));
                }
                case ROOM_COLUMN -> CellMapper.Computed.orEmpty(BorgBackups.isBorg(storage)
                    ? BorgStoragePage.holds(storage, access) : room(name, access));
                default -> null;
            };
        };
    }

    /**
     * @return when the newest complete backup of an app, or dump of a database, went to each storage, in two reads;
     *         a storage none went to is absent
     */
    private static @NonNull Map<Integer, Instant> lastBackups(@NonNull List<Object> ids) {
        List<Integer> keys = new ArrayList<>();
        for (Object id : ids) {
            if (id instanceof Integer key) {
                keys.add(key);
            }
        }
        Map<Integer, Instant> last = new HashMap<>();
        if (keys.isEmpty()) {
            return last;
        }
        // The newest by when it was MADE (InstanceBackupModel.madeAt): a backup that kept its start by that start, one
        // written before backups kept it by its row's time, each read apart so neither engine's order of nulls
        // decides; an archive a read found is written later than it was made and never wins on its row's time.
        for (boolean kept : List.of(true, false)) {
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.STATUS.eq(
                    InstanceBackupModel.STATUS_COMPLETE))
                .where(kept ? InstanceBackupModel.STARTED_AT.isNotNull() : InstanceBackupModel.STARTED_AT.isNull())
                .orderBy(kept ? InstanceBackupModel.STARTED_AT : InstanceBackupModel.CREATED_AT, SortOrder.DESC)
                .firstOfEach(InstanceBackupModel.TARGET_ID, keys).forEach((target, backup) -> {
                    Instant at = InstanceBackupModel.madeAt(backup);
                    if (at != null) {
                        last.merge(target, at, (one, other) -> one.isAfter(other) ? one : other);
                    }
                });
        }
        Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.STATUS.eq(BackupStatus.COMPLETE.key()))
            .orderBy(DatabaseDumpModel.CREATED_AT, SortOrder.DESC)
            .firstOfEach(DatabaseDumpModel.TARGET_ID, keys).forEach((target, dump) -> {
                Instant at = dump.get(DatabaseDumpModel.CREATED_AT);
                if (at != null) {
                    last.merge(target, at, (one, other) -> one.isAfter(other) ? one : other);
                }
            });
        return last;
    }

    /** @return "Sign-in refused since 27-11-2026 03:00" while the storage's checks fail, else null */
    static @Nullable String failure(@NonNull String name, @NonNull AccessContext access) {
        StorageReadings.Reading reading = StorageReadings.of(name);
        StorageCheck check = reading.check();
        if (check == null || check.isUsable() || reading.failingSince() == null) {
            return null;
        }
        return access.text(HohenheimMicrocopy.BACKUP_TARGET.of("failing_since")
            .withArg("reason", Objects.requireNonNull(check.problem()).copy())
            .withArg("since", reading.failingSince()));
    }

    /** @return the room the storage last told, "318 GB of 500 GB", else null */
    static @Nullable String room(@NonNull String name, @NonNull AccessContext access) {
        StorageRoom room = StorageReadings.of(name).room();
        return room == null ? null : access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_of")
            .withArg("free", room.freeBytes()).withArg("total", room.totalBytes()));
    }

    /**
     * @param adderNames the names of who added the page's storages, the viewer left out
     * @param subjects   the storage's manage-grant subjects, empty for the operator's, null when unreadable
     * @return "You" for the viewer, the name of who added it (the person alone, never a credential), else for a
     *         storage older than that record its owner's name or "An administrator" for the operator's
     */
    private static @Nullable String addedBy(@NonNull Row storage, @NonNull Map<PrincipalRef, String> adderNames,
                                            @Nullable Set<String> subjects, @NonNull Map<String, String> labels,
                                            @NonNull Set<String> mine, @NonNull AccessContext access) {
        PrincipalRef by = BackupTargetModel.addedByOf(storage);
        if (by != null) {
            String named = by.equals(access.principal().reference())
                ? access.text(HohenheimMicrocopy.BACKUP_TARGET.of("added_by_you")) : adderNames.get(by);
            if (named != null) {
                return named;
            }
        }
        if (subjects == null) {
            return null;
        }
        if (subjects.isEmpty()) {
            return access.text(HohenheimMicrocopy.BACKUP_TARGET.of("added_by_administrator"));
        }
        for (String subject : subjects) {
            if (mine.contains(subject)) {
                return access.text(HohenheimMicrocopy.BACKUP_TARGET.of("added_by_you"));
            }
        }
        List<String> names = new ArrayList<>();
        for (String subject : subjects) {
            names.add(labels.getOrDefault(subject, subject));
        }
        return String.join(", ", names);
    }

    /** @return the facts the storage's kind names in a list, none for a storage whose settings cannot be read */
    private static @NonNull List<StorageFact> listedFacts(@NonNull Row storage) {
        List<StorageFact> listed = new ArrayList<>();
        for (StorageFact fact : facts(storage)) {
            if (fact.listed() != null) {
                listed.add(fact);
            }
        }
        return listed;
    }

    /** @return every fact the storage's kind shows of where it is, none when its settings cannot be read */
    private static @NonNull List<StorageFact> facts(@NonNull Row storage) {
        try {
            // Facts read only the kind and its settings; the owner decides reach, which no fact shows.
            return StorageKinds.facts(HohenheimStorages.declarationOf(storage, StorageOwner.OPERATOR));
        } catch (RuntimeException unreadable) {
            return List.of();
        }
    }

    /**
     * @param first the place itself (the first listed fact, in its kind's words) when true, else the rest as one line
     *              under it ("bucket tadoma-releases, folder site")
     */
    static @Nullable String place(@NonNull List<StorageFact> listed, @NonNull AccessContext access, boolean first) {
        if (listed.isEmpty()) {
            return null;
        }
        if (first) {
            return access.text(Objects.requireNonNull(listed.getFirst().listed()));
        }
        List<String> rest = new ArrayList<>();
        for (StorageFact fact : listed.subList(1, listed.size())) {
            rest.add(access.text(Objects.requireNonNull(fact.listed())));
        }
        return rest.isEmpty() ? null : String.join(", ", rest);
    }

    /** A storage's page: where it is, the room it last told and what uses it. */
    private static @NonNull RecordOverview<Row> overview() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.BACKUP_TARGET.of("overview"))
            .withoutFields()
            .widgets(BackupTargetParts::widgets);
    }

    /**
     * @return each secret the storage's kind holds and the storage stores, saying it is set and never shown: a
     *         secret is replaced through the form's own stored-secret entry, never read back here
     */
    private static @NonNull List<WidgetFact> secrets(@NonNull Row storage, @NonNull AccessContext access) {
        // Read whole: a page's record may come projected or masked, and only whether a secret is stored is shown.
        Row whole = Models.get(BackupTargetModel.class).findById(storage.get(BackupTargetModel.ID));
        List<WidgetFact> secrets = new ArrayList<>();
        StorageKindInfo kind = whole == null ? null : StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(whole));
        if (kind == null) {
            return secrets;
        }
        Map<String, Object> settings = RawValues.map(whole.get(BackupTargetModel.SETTINGS));
        for (Field<?, ?> field : kind.getSchema().getFields().values()) {
            Object value = settings.get(field.getName());
            if (field.isSecret() && value != null && !String.valueOf(value).isEmpty()) {
                secrets.add(WidgetFact.of(access.text(FieldLabels.labelFor(field)),
                    access.text(HohenheimMicrocopy.BACKUP_TARGET.of("secret_stored"))));
            }
        }
        return secrets;
    }

    /** @return "SFTP server, added by Mira Voss on 14-10-2026", the page's line of what it is and who added it */
    static @NonNull Microcopy added(@NonNull Row storage, @NonNull AccessContext access) {
        StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
        Microcopy kindWords = kind == null
            ? Microcopy.literal(String.valueOf((Object) storage.get(BackupTargetModel.KIND))) : kind.getLabel();
        Instant at = storage.get(BackupTargetModel.CREATED_AT);
        PrincipalRef by = BackupTargetModel.addedByOf(storage);
        Microcopy line = by == null ? HohenheimMicrocopy.BACKUP_TARGET.of("added_on")
            : HohenheimMicrocopy.BACKUP_TARGET.of("added_by_on")
                .withArg("person", HistoryText.actorName(by, access));
        return line.withArg("kind", kindWords).withArg("at", at);
    }

    /**
     * @return the storage's kind in its reader's words ("Borg repository"), the line a pick draws under its name; null
     *         for a kind this build does not know
     */
    static @Nullable String kindLine(@NonNull Row storage, @Nullable LocaleChain chain,
                                     @Nullable AccessContext reader) {
        StorageKindInfo kind = StorageKindRegistry.REGISTRY.get(HohenheimStorages.kindOf(storage));
        if (kind == null) {
            return null;
        }
        return reader != null ? reader.text(kind.getLabel())
            : chain == null ? null : kind.getLabel().resolve(chain, null);
    }

    /** @return whether no customer owns the storage; an owner that cannot be read is never taken for the operator */
    private static boolean operators(@NonNull Row storage) {
        try {
            return HohenheimStorages.ownerOf(storage) instanceof StorageOwner.Operator;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static @NonNull WidgetTree widgets(@NonNull Row storage, @NonNull AccessContext access) {
        if (BorgBackups.isBorg(storage)) {
            // FO144 3a: a Borg repository's page draws what its last whole read kept, and its key to an administrator.
            return BorgStoragePage.widgets(storage, access);
        }
        String panelSlug = CmsSupport.panelSlug(access.conduit());
        String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        List<WidgetInstance> main = new ArrayList<>();
        List<WidgetFact> where = new ArrayList<>();
        for (StorageFact fact : facts(storage)) {
            where.add(WidgetFact.of(access.text(fact.label()), fact.value()));
        }
        String host = HohenheimStorages.hostRecordOf(storage);
        if (host != null) {
            where.add(WidgetFact.of(access.text(HohenheimMicrocopy.BACKUP_TARGET.of("follows_host")), host));
        }
        main.add(CardWidget.ofFacts(HohenheimMicrocopy.BACKUP_TARGET.of("card_where"), where));
        // One card per secret the storage holds, named by it as the board draws "Password": set, never shown.
        for (WidgetFact secret : secrets(storage, access)) {
            main.add(CardWidget.ofFacts(Microcopy.literal(secret.label()), List.of(WidgetFact.of(
                access.text(HohenheimMicrocopy.BACKUP_TARGET.of("secret_stored")),
                access.text(HohenheimMicrocopy.BACKUP_TARGET.of("secret_never_shown"))))));
        }
        StorageUsage.Counts counts = StorageUsage.of(storage);
        List<WidgetFact> used = StorageUsage.facts(storage, panelSlug, access);
        main.add(counts.inUse()
            ? CardWidget.ofFacts(HohenheimMicrocopy.BACKUP_TARGET.of("card_used_by"),
                HohenheimMicrocopy.BACKUP_TARGET.of("in_use_lead"), used)
            : CardWidget.ofFacts(HohenheimMicrocopy.BACKUP_TARGET.of("card_used_by"), used));
        if (HohenheimAccess.isAdmin(access) && operators(storage)) {
            // The board's Private address card, to an administrator alone: the switch's state, changed on Edit.
            boolean allowed = Boolean.TRUE.equals(storage.get(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED));
            main.add(CardWidget.ofFacts(HohenheimMicrocopy.BACKUP_TARGET.of("card_private_address"),
                HohenheimMicrocopy.BACKUP_TARGET.of("private_address_lead"), List.of(WidgetFact.of(
                    access.text(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_private_addresses")),
                    access.text(HohenheimMicrocopy.BACKUP_TARGET.of(allowed ? "private_address_on"
                        : "private_address_off"))))));
        }

        WidgetInstance looked = StorageLook.card(storage, panelSlug, access);
        if (looked != null) {
            main.add(looked);
        }

        List<WidgetInstance> side = new ArrayList<>();
        StorageReadings.Reading reading = StorageReadings.of(name);
        List<WidgetFact> room = new ArrayList<>();
        Microcopy roomLead = null;
        if (reading.room() != null && reading.roomReadAt() != null) {
            roomLead = HohenheimMicrocopy.BACKUP_TARGET.of("room_read_lead").withArg("at", reading.roomReadAt());
            room.add(WidgetFact.of(access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_left")),
                access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_left_value")
                    .withArg("free", reading.room().freeBytes()))));
            room.add(WidgetFact.of(access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_used")),
                access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_used_value")
                    .withArg("used", reading.room().totalBytes() - reading.room().freeBytes())
                    .withArg("total", reading.room().totalBytes()))));
        } else {
            room.add(WidgetFact.of(access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_left")),
                access.text(HohenheimMicrocopy.BACKUP_TARGET.of("room_unknown_detail"))));
        }
        String failing = failure(name, access);
        if (failing != null) {
            room.add(WidgetFact.of(access.text(HohenheimMicrocopy.BACKUP_TARGET.of("last_check")), failing));
        }
        Microcopy roomTitle = HohenheimMicrocopy.BACKUP_TARGET.of("card_room");
        if (roomLead != null && reading.room().totalBytes() > 0) {
            // The board's usage bar over the facts: the framework gauge, so the reading's own sizes say it.
            long usedBytes = reading.room().totalBytes() - reading.room().freeBytes();
            WidgetInstance gauge = AppOverview.gauge(HohenheimMicrocopy.BACKUP_TARGET.of("room_used"),
                UsageData.bytes(usedBytes, reading.room().totalBytes(), reading.roomReadAt().toString()));
            side.add(CardWidget.of(roomTitle, roomLead, new WidgetTree(List.of(gauge, FactListWidget.of(room)))));
        } else {
            side.add(roomLead == null ? CardWidget.ofFacts(roomTitle, room)
                : CardWidget.ofFacts(roomTitle, roomLead, room));
        }
        return AppOverview.compose(List.of(), main, side);
    }

    private static @NonNull CmsActionResult testWords(@NonNull TestOutcome outcome) {
        if (outcome.failure() != null) {
            return CmsActionResult.errorToast(HohenheimMicrocopy.BACKUP_TARGET.of("test_failed")
                .withArg("reason", outcome.shown(WithheldFailure.showsDetail(RouteScope.currentConduit()))));
        }
        return CmsActionResult.toast(HohenheimMicrocopy.BACKUP_TARGET.of("test_ok")
            .withArg("name", outcome.name()));
    }
}
