package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.ControlPlaneFences;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.storage.StorageKindInfo;
import be.elevenways.zenit.common.storage.StorageKindRegistry;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.function.Supplier;

/**
 * A storage a person declared (board FO128 "Hohenheim: storages"): its name, its kind and that kind's settings, the
 * record Hohenheim's declared-storage source hands the storage layer. The table keeps its first name.
 *
 * AIDEV-NOTE: the kind and its settings are the storage layer's own fields ({@link StorageKindRegistry}): Hohenheim
 * names no kind and no setting, so a storage module adds a kind here with no change. Rows written before (kinds
 * {@code hohenheim:filesystem} and {@code hohenheim:ssh}) resolve to the framework's kinds through
 * {@link be.elevenways.hohenheim.HohenheimStoredIds} and are never rewritten. Who owns a storage is who holds its
 * {@code manage} grant (the ProjectModel rule: no owner column); none is the operator. Who ADDED it is
 * {@link #ADDED_BY}, stamped at its create from the work's identity: an administrator adding an operator's storage is
 * named there although no grant names them. {@link #PRIVATE_ADDRESSES_ALLOWED} and {@link #SHARED} are an operator's
 * switches: a tenant's storage never reaches a private address and is never shared, and every write of one stores
 * both off (HohenheimStorages.keepSwitchesOperators); M009_StorageChoices turned the first on for every storage older
 * than it that no manage grant named.
 */
public class BackupTargetModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("backup_target");
    /** The backup target model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<BackupTargetModel> REF = ModelRef.of(BackupTargetModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a backup target is named by in an assistant's tools: "BT12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "BT"));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("backup_target_name"))
        .build());

    public static final EnumField KIND = SCHEMA.addField(StorageKindRegistry.kindField("kind")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind"))
        .build());

    public static final SchemaField SETTINGS = SCHEMA.addField(StorageKindRegistry.settingsField("settings", "kind")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("settings"))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** An operator's storage may reach an address inside a private network, while the boot allows that too. */
    public static final BooleanField PRIVATE_ADDRESSES_ALLOWED = SCHEMA.addField(
        BooleanField.builder("private_addresses_allowed").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_private_addresses"))
            .help(HohenheimMicrocopy.HELP.of("storage_private_addresses"))
            .build());

    /** "Everyone may use it": an operator's storage every customer may choose, seeing its name and kind only. */
    public static final BooleanField SHARED = SCHEMA.addField(BooleanField.builder("shared").defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_shared"))
        .help(HohenheimMicrocopy.HELP.of("storage_shared"))
        .build());

    /** Who added the storage, as a {@link PrincipalRef#key()}; null for a storage older than the column. */
    public static final StringField ADDED_BY = SCHEMA.addField(StringField.builder().name("added_by").nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_added_by"))
        .build());

    /**
     * What Hohenheim read of the repository a storage of a kind keeping no files names (a Borg repository): its id and
     * mode, set when it is created or attached; null for every other storage.
     *
     * AIDEV-NOTE: never a secret (the passphrase and the repository key are settings of the kind, encrypted), so a
     * read and a history row may show it; another id answering at the same address later is refused by the check.
     */
    public static final SchemaField REPOSITORY = SCHEMA.addField(SchemaField.builder("repository").build());

    /**
     * When the newest recovery archive sent here read the database, its name on the storage and whether a passphrase
     * seals it; null while none was sent. What a restored server lists ends there, so it says whether a later backup
     * asks for another archive (KeepRecoveryArchive).
     */
    public static final DateTimeField RECOVERY_MADE_AT = SCHEMA.addField(
        DateTimeField.builder().name("recovery_made_at").build());
    public static final StringField RECOVERY_KEY = SCHEMA.addField(
        StringField.builder().name("recovery_key").nullable(true).filterable(false).build());
    public static final BooleanField RECOVERY_SEALED = SCHEMA.addField(
        BooleanField.builder("recovery_sealed").nullable(true).build());

    /** What the newest look for backups without a record found here (FoundBackups.Looked); null before one. */
    public static final SchemaField LOOKED = SCHEMA.addField(SchemaField.builder("looked").build());

    /**
     * When somebody last said they keep the recovery sheet of this storage, who, and a digest of what stood on it: a
     * storage or key changed since is asked for again (RecoverySheet). The digest is of its keys too, so it is stored
     * as they are and never told to a master.
     */
    public static final DateTimeField SHEET_KEPT_AT = SCHEMA.addField(
        DateTimeField.builder().name("sheet_kept_at").build());
    public static final StringField SHEET_KEPT_BY = SCHEMA.addField(
        StringField.builder().name("sheet_kept_by").nullable(true).filterable(false).build());
    public static final StringField SHEET_KEPT_OF = SCHEMA.addField(
        StringField.builder().name("sheet_kept_of").nullable(true).secret().encrypted().build());

    static {
        SCHEMA.setDisplayFields(NAME);
        // Deleting a target used to succeed while COMPLETE backup rows still pointed at
        // it, so the restore failed at USE (backup_target_missing, long after the
        // decision) instead of the delete failing at the point of decision. Refusal over
        // cascade, deliberately: a COMPLETE backup row is the user's recovery asset, and
        // a config-page delete must never silently convert it to non-restorable. A dead
        // target is a config row -- REPAIR it (edit its settings) rather than deleting
        // it out from under its rows. Schema hook, so it runs on EVERY delete path
        // (admin resource, model.delete, criteria delete) -- the HostModel rule.
        SCHEMA.addBeforeRemoveHook(BackupTargetModel::refuseRemovalWhileReferenced);
        // Who added it, stamped once on every create path (a form, a tool, a seeder): the work's own principal.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.get(ID) == null && row.get(ADDED_BY) == null) {
                ExecutionIdentity identity = ExecutionIdentity.current();
                PrincipalRef by = identity == null ? null : identity.principalRef();
                // A person, never the system's own work: an unattended create names nobody, as an older row does.
                row.set(ADDED_BY, by == null || !by.kind().human() ? null : by.key());
            }
        });
    }

    /** THE key every choice of a storage and every storage delete serialize on. */
    private static final LeaseKeys.Singleton REFERENCES = LeaseKeys.singleton(HohenheimIds.id("storage_references"),
        "hohenheim_storage_references");

    /**
     * Holds the storages' references until the write transaction ends: whether a storage is in use, and its delete,
     * are then one step a concurrent choice of it waits for, or follows and finds the storage gone.
     *
     * AIDEV-NOTE: needed for {@code managed_databases.backup_target_id}, which has no foreign key (M009_StorageChoices),
     * for a site's "Files kept in" and for the dump setting the upgrade seeder adopts, which name a storage by its
     * name; the referencing columns that have one are closed by the constraint. One key for all storages: a delete
     * names its doomed rows only through its criteria, and choices and deletes of a storage are rare.
     *
     * @throws DomainRefusal {@code IN_PROGRESS} past the lease wait
     */
    public static void serializeReferences() {
        ControlPlaneFences.hold(Models.get(BackupTargetModel.class), REFERENCES.key());
    }

    /**
     * Refuses a write choosing a storage that is gone, under the storages' references ({@link #serializeReferences}).
     *
     * @param chosen the storage the write chooses, as criteria on this model
     * @param gone   the choice's refusal when no storage matches
     * @throws Violations {@code gone}'s refusal
     */
    public static void requireChosen(@NonNull Criteria chosen, @NonNull Supplier<Violations> gone) {
        ControlPlaneFences.requireChosen(Models.get(BackupTargetModel.class), REFERENCES.key(), chosen, gone);
    }

    /**
     * Refuses a write choosing a storage by id that is gone; the choice holds the storages' references first.
     *
     * @throws Violations {@code storage_gone} on the field
     */
    public static void refuseGoneChoice(@NonNull Row row, @NonNull IntegerField field) {
        if (!row.isWritten(field)) {
            return;
        }
        Integer chosen = row.get(field);
        if (chosen == null) {
            return;
        }
        requireChosen(ID.eq(chosen),
            () -> Violations.ofField(field.getName(), chosen, HohenheimMicrocopy.VIOLATIONS.of("storage_gone")));
    }

    /**
     * Refuses a write choosing, for files, a storage whose kind keeps no files (a Borg repository): by the kind's fact,
     * never its name. A kind no module of this process registers is not judged here; opening it refuses.
     *
     * @param refusal the key, under the violations' words, of what the chooser says ({@code {$name}}, {@code {$kind}})
     * @throws Violations that refusal on the field
     */
    public static void refuseKeepsNoFiles(@NonNull Row row, @NonNull IntegerField field, @NonNull String refusal) {
        if (!row.isWritten(field)) {
            return;
        }
        Integer chosen = row.get(field);
        Row storage = chosen == null ? null : Models.get(BackupTargetModel.class).findById(chosen);
        if (storage == null) {
            return;
        }
        StorageKindInfo kind;
        try {
            kind = StorageKindRegistry.REGISTRY.get(
                StorageKindRegistry.current(String.valueOf((Object) storage.get(KIND))));
        } catch (IllegalArgumentException unreadable) {
            return;
        }
        if (kind != null && !kind.keepsFiles()) {
            throw Violations.ofField(field.getName(), chosen, HohenheimMicrocopy.VIOLATIONS.of(refusal)
                .withArg("name", String.valueOf((Object) storage.get(NAME))).withArg("kind", kind.getLabel()));
        }
    }

    /** @return who added the storage, null when it is older than the column or names no principal known here */
    public static @Nullable PrincipalRef addedByOf(@NonNull Row storage) {
        return PrincipalRef.fromKey(storage.get(ADDED_BY));
    }

    /**
     * @return the name of the target {@code id}, null for none or one gone: a target is named by its name between
     *         servers, ids never travel
     */
    public static @Nullable String nameOf(@Nullable Integer id) {
        Row row = id == null ? null : Models.get(BackupTargetModel.class).findById(id);
        return row == null ? null : row.get(NAME);
    }

    /** @return the id of the target here of that name, null for no name or no such target here */
    public static @Nullable Integer idNamed(@Nullable Object name) {
        Row row = name instanceof String text ? Models.get(BackupTargetModel.class).find().where(NAME.eq(text))
            .first() : null;
        return row == null ? null : row.get(ID);
    }

    /**
     * Refuse deleting a target that backup rows still point at, that a LIVE instance declares
     * as its destination, or that the control-plane backup setting names; once the refusal
     * passed, detach the trashed instances and FAILED backups that still point at it.
     *
     * AIDEV-NOTE: a TRASHED instance does not refuse the removal (the HostModel lesson,
     * 2026-09-24). Counting it made every target a destroyed workload ever backed up to
     * permanently undeletable under enforced foreign keys: nothing purges a trashed row. Its
     * backup_target_id is a DESTINATION for future backups, and a trashed instance takes
     * none, so it is cleared (InstanceModel.detachTrashed). Its existing backups are
     * untouched: restore resolves {@code instance_backups.target_id}, never the instance's
     * pointer, and a COMPLETE or UPLOADING backup still refuses the delete below.
     *
     * AIDEV-NOTE: FAILED backup rows do NOT block. They are evidence rows whose error
     * text already carries the possibly-surviving key; counting them would make a target
     * with only junk rows undeletable for nothing. UPLOADING and COMPLETE rows do count
     * -- those are (or are becoming) restorable artifacts. Since foreign keys are enforced
     * (below), a FAILED row cannot keep pointing at a deleted target either, so once the
     * refusal passed they are DETACHED (target_id cleared, the row and its error text kept).
     *
     * AIDEV-NOTE: the foreign keys are ENFORCED since 2026-09-23: zenit opens SQLite with
     * foreign_keys=on (zenit 8a86d3c2) and hohenheim keeps it on (HohenheimDatabase).
     * {@code instance_backups.target_id} and {@code instances.backup_target_id} reference
     * {@code backup_targets(id)} with no delete action, so the DELETE itself now refuses a
     * target anything still points at -- as a raw "FOREIGN KEY constraint failed". This hook
     * stays THE readable refusal (it names the target and counts what holds it, at the point
     * of decision); every other row the constraint would count is detached first, so the raw
     * error is never what an operator sees. The count-then-delete race
     * this note used to describe is closed by the constraint: a backup that starts between
     * the count and the delete makes the delete fail instead of orphaning the backup.
     *
     * The delete's transaction (a schema with remove hooks removes in one) holds the storages' references
     * ({@link #serializeReferences}) before anything is counted, and so does every write choosing a storage for a
     * database ({@link #refuseGoneChoice}), whose column has no foreign key: the count and the delete are one step a
     * concurrent choice waits for. On SQLite the write transaction is that step already.
     *
     * AIDEV-NOTE: the control-plane comparison is by NAME because the setting stores a
     * name, and that is only deterministic because {@code backup_targets.name} carries the
     * {@code backup_targets_name_unique} index (M001_HohenheimBaseline). Before it, two targets
     * could share a name, {@code ControlPlaneBackups.requireDestination} resolved whichever
     * the store returned first, and this refusal protected an arbitrary one of them. Do not
     * drop that index without moving the setting to an id.
     *
     * AIDEV-NOTE: database dumps ({@link DatabaseDumpModel}) count beside the instance backups, but EVERY dump row
     * holds its target, a failed one included: a failed dump's artifact may survive (a cleanup or a boot settle that
     * could not reach the target names its key), and only the row's own delete, through its target, removes it. The
     * dump setting's target refuses like the control-plane one: both are named by the same unique {@code name}.
     *
     * @throws Violations {@code backup_target_in_use}, {@code backup_target_control_plane},
     *                    {@code backup_target_database_dumps} or, for databases choosing the storage as their own
     *                    (that column has no foreign key: M009_StorageChoices), {@code backup_target_database_own}
     */
    static void refuseRemovalWhileReferenced(@NonNull RemoveFromDatasource context) {
        serializeReferences();
        String controlPlane = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        // Read as the dumps read it (DatabaseBackups.configuredTargetName): a padded name still names the storage.
        String dumpsSetting = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_TARGET);
        String dumps = dumpsSetting == null ? null : dumpsSetting.trim();
        context.eachDoomedRow(doomed -> {
            Integer targetId = doomed.get(ID);
            if (targetId == null) {
                return;
            }
            String name = String.valueOf((Object) doomed.get(NAME));
            if (controlPlane != null && !controlPlane.isBlank()
                    && controlPlane.equals(name)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_control_plane")
                    .withArg("name", name));
            }
            if (name.equals(dumps)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_database_dumps")
                    .withArg("name", name));
            }
            Criteria held = Criteria.or(
                InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE),
                InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UNCHECKED),
                InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING));
            long backups = Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.TARGET_ID.eq(targetId))
                .where(held)
                .count()
                + Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.TARGET_ID.eq(targetId))
                .count()
                + Models.get(SiteFileBackupModel.class).find()
                .where(SiteFileBackupModel.TARGET_ID.eq(targetId))
                .count();
            long apps = Models.get(InstanceModel.class).find()
                .where(InstanceModel.BACKUP_TARGET_ID.eq(targetId))
                .count();
            if (backups > 0 || apps > 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_in_use")
                    .withArg("name", name)
                    .withArg("backups", HohenheimCounts.of("backups", backups))
                    .withArg("instances", HohenheimCounts.of("instances", apps)));
            }
            long databases = Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.BACKUP_TARGET_ID.eq(targetId))
                .count();
            if (databases > 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_database_own")
                    .withArg("name", name)
                    .withArg("databases", HohenheimCounts.of("databases", databases)));
            }
            InstanceModel.detachTrashed(InstanceModel.BACKUP_TARGET_ID,
                InstanceModel.BACKUP_TARGET_ID.eq(targetId));
            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.TARGET_ID.eq(targetId))
                .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_FAILED))
                .assign(InstanceBackupModel.TARGET_ID, null)
                .updateAll();
        });
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("storage", "storages", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("opslagplaats", "opslagplaatsen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "BackupTarget"; }
    @Override public String getTableName() { return "backup_targets"; }
    @Override public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
