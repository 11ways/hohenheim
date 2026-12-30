package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.behaviour.SoftDeleteBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A managed database provisioned as a container by ManagedDatabase. Stores the desired
 * configuration (engine, image, credentials, initial database); runtime state (published
 * port, container id) is read from Docker on demand, not persisted.
 *
 * AIDEV-NOTE: the ENGINE tokens declared here are the vocabulary's one home. The server's
 * {@code ManagedDatabase.Engine} (which this common class cannot see) carries each token
 * as its own constant and resolves through {@code Engine.forToken}; a drift test binds the
 * two sets, so adding an engine on one side alone fails the build.
 */
public class DatabaseModel extends Model implements GeneratedRowsHoldNoData {

    public static final Identifier MODEL_ID = HohenheimIds.id("database");
    /** The database model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DatabaseModel> REF = ModelRef.of(DatabaseModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a database is named by in an assistant's tools: "DB12"; its dumps' archives are named by it. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "DB").requiredAtBirth(database -> true));

    /** {@link #STATUS} value while the container is being provisioned. */
    public static final String STATUS_PROVISIONING = "provisioning";

    /** {@link #STATUS} value for a provisioned, usable database. */
    public static final String STATUS_ACTIVE = "active";

    /** {@link #STATUS} value when provisioning failed. */
    public static final String STATUS_FAILED = "failed";

    /**
     * {@link #STATUS} value when a destroy could not verify its teardown: the record (and
     * the only copy of {@code db_password}) is deliberately KEPT, the container may still
     * run, and the operator retries or force-destroys explicitly.
     */
    public static final String STATUS_DESTROY_FAILED = "destroy_failed";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("database_name"))
        .build());
    /** {@link #ENGINE} token of the PostgreSQL engine. */
    public static final String ENGINE_POSTGRES = "postgres";

    /** {@link #ENGINE} token of the MySQL engine. */
    public static final String ENGINE_MYSQL = "mysql";

    /** {@link #ENGINE} token of the Redis engine. */
    public static final String ENGINE_REDIS = "redis";

    /** {@link #ENGINE} token of the MongoDB engine. */
    public static final String ENGINE_MONGO = "mongo";

    public static final EnumField ENGINE = SCHEMA.addField(engineFieldBuilder("engine")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind"))
        .help(HohenheimMicrocopy.HELP.of("engine"))
        .build());

    /**
     * The schema-field builder carrying the engine vocabulary, so a second column storing
     * an engine token (a template's declared database) can never drift from this one.
     * Callers finish it with their own label/help, never with more values. The declaration's order is the order every
     * choice of a kind is offered in (board FO135: MySQL, PostgreSQL, MongoDB, then Redis), as is the server's Engine.
     */
    public static EnumField.Builder engineFieldBuilder(String name) {
        return EnumField.builder(name)
            .value(ENGINE_MYSQL, v -> v.displayName("MySQL")
                .label(HohenheimMicrocopy.DB_ENGINE.of(ENGINE_MYSQL)).icon("database").color(ColorHue.ORANGE))
            .value(ENGINE_POSTGRES, v -> v.displayName("PostgreSQL")
                .label(HohenheimMicrocopy.DB_ENGINE.of(ENGINE_POSTGRES)).icon("database").color(ColorHue.BLUE))
            .value(ENGINE_MONGO, v -> v.displayName("MongoDB")
                .label(HohenheimMicrocopy.DB_ENGINE.of(ENGINE_MONGO)).icon("leaf").color(ColorHue.GREEN))
            .value(ENGINE_REDIS, v -> v.displayName("Redis")
                .label(HohenheimMicrocopy.DB_ENGINE.of(ENGINE_REDIS)).icon("bolt").color(ColorHue.RED));
    }

    public static final StringField IMAGE = SCHEMA.addField(StringField.builder().name("image")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image"))
        .help(HohenheimMicrocopy.HELP.of("image"))
        .build());
    public static final StringField DB_USER = SCHEMA.addField(StringField.builder().name("db_user")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("db_user"))
        .help(HohenheimMicrocopy.HELP.of("db_user"))
        .build());
    /** Goes by {@code password} as an input (a tool's argument, a form's entry); its column keeps its stored name. */
    public static final StringField DB_PASSWORD = SCHEMA.addField(StringField.builder().name("db_password")
        .inputName("password")
        .secret()
        .encrypted()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("db_password"))
        .help(HohenheimMicrocopy.HELP.of("db_password"))
        .build());
    public static final StringField DB_NAME = SCHEMA.addField(StringField.builder().name("db_name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("db_name"))
        .help(HohenheimMicrocopy.HELP.of("db_name"))
        .build());
    public static final BooleanField EPHEMERAL = SCHEMA.addField(BooleanField.builder("ephemeral")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("ephemeral"))
        .help(HohenheimMicrocopy.HELP.of("ephemeral"))
        .build());
    // Optional container resource caps (null = unlimited).
    public static final IntegerField MEMORY_LIMIT_MB = SCHEMA.addField(InstanceKindFields.memoryLimit());
    public static final DoubleField CPU_LIMIT = SCHEMA.addField(InstanceKindFields.cpuLimit());
    /**
     * The provisioning state, with the badge facets every surface renders it through.
     *
     * AIDEV-NOTE: this field is THE home of the status vocabulary. The site-databases tab
     * used to switch on the raw strings and knew only three of the four -- destroy_failed
     * (the one state carrying an operator obligation) rendered as a neutral grey pill with
     * no icon, exactly where an operator looks for it. Every surface now derives an
     * EnumBadgeState from here; nothing re-spells the colours.
     */
    public static final EnumField STATUS = SCHEMA.addField(statusFieldBuilder("status")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("status")).build());

    /**
     * The schema-field builder carrying the provisioning-status vocabulary, so a second
     * record with the same lifecycle (a shared {@link DatabaseEngineModel}) reads and
     * renders it from this one home.
     */
    public static EnumField.Builder statusFieldBuilder(String name) {
        return EnumField.builder(name)
            .value(STATUS_PROVISIONING, v -> v.displayName("Provisioning")
                .label(HohenheimMicrocopy.DATABASE_STATUS.of(STATUS_PROVISIONING)).icon("rotate")
                .color(BadgeVariant.WARNING))
            .value(STATUS_ACTIVE, v -> v.displayName("Active")
                .label(HohenheimMicrocopy.DATABASE_STATUS.of(STATUS_ACTIVE)).icon("circle-check")
                .color(BadgeVariant.SUCCESS))
            .value(STATUS_FAILED, v -> v.displayName("Failed")
                .label(HohenheimMicrocopy.DATABASE_STATUS.of(STATUS_FAILED)).icon("circle-xmark")
                .color(BadgeVariant.DESTRUCTIVE))
            .value(STATUS_DESTROY_FAILED, v -> v.displayName("Destroy failed")
                .label(HohenheimMicrocopy.DATABASE_STATUS.of(STATUS_DESTROY_FAILED)).icon("triangle-exclamation")
                .color(BadgeVariant.DESTRUCTIVE));
    }

    /** {@link #outcomeOf} value: work is still in flight, so a watcher keeps waiting. */
    public static final String OUTCOME_PENDING = "pending";

    /** {@link #outcomeOf} value: the record settled usable. */
    public static final String OUTCOME_OK = "ok";

    /** {@link #outcomeOf} value: the record settled on a failure carrying a reason. */
    public static final String OUTCOME_FAILED = "failed";

    /**
     * THE watcher's fact about a status, so nothing outside this class ever spells a list
     * of "in flight" statuses: every declared {@link #STATUS} value maps here, and
     * {@link #declaresOutcome} is what a drift test asks so a fifth status cannot land
     * without a decision.
     *
     * An UNRECOGNISED status is {@link #OUTCOME_PENDING}, which is the fail-closed answer:
     * a poller keeps waiting and eventually times out naming what it saw, rather than
     * reporting a success or a failure the vocabulary never declared.
     */
    private static final Map<String, String> STATUS_OUTCOMES = Map.of(
        STATUS_PROVISIONING, OUTCOME_PENDING,
        STATUS_ACTIVE, OUTCOME_OK,
        STATUS_FAILED, OUTCOME_FAILED,
        STATUS_DESTROY_FAILED, OUTCOME_FAILED);

    /** How a status lands for something waiting on it: pending, ok or failed. */
    public static String outcomeOf(String status) {
        String outcome = status == null ? null : STATUS_OUTCOMES.get(status);
        return outcome == null ? OUTCOME_PENDING : outcome;
    }

    /** Whether the vocabulary DECLARES an outcome for this status (the drift test's question). */
    public static boolean declaresOutcome(String status) {
        return status != null && STATUS_OUTCOMES.containsKey(status);
    }

    /** {@link #PLACEMENT} value: the record's engine is its own container. */
    public static final String PLACEMENT_DEDICATED = "dedicated";

    /** {@link #PLACEMENT} value: the record is a logical database on a shared engine. */
    public static final String PLACEMENT_SHARED = "shared";

    /**
     * Where the database lives: its own engine container, or a logical database on a
     * host-shared engine ({@link #ENGINE_ID}). THE placement vocabulary's one home; every
     * server-side branch reads {@link #isShared(Row)}.
     *
     * AIDEV-NOTE: nullable, and null reads as DEDICATED on purpose: every record written
     * before 2026-09-02 owns its own container, and the migration that added this column
     * must not have to rewrite them to say so. New records always carry an explicit value
     * (the before-validate hook below defaults it), so null is a fact about age, never a
     * third placement.
     */
    public static final EnumField PLACEMENT = SCHEMA.addField(EnumField.builder("placement")
        .value(PLACEMENT_DEDICATED, v -> v.displayName("Dedicated")
            .label(HohenheimMicrocopy.DATABASE_PLACEMENT.of(PLACEMENT_DEDICATED)).icon("box")
            .color(BadgeVariant.SECONDARY))
        .value(PLACEMENT_SHARED, v -> v.displayName("Shared")
            .label(HohenheimMicrocopy.DATABASE_PLACEMENT.of(PLACEMENT_SHARED)).icon("layer-group").color(ColorHue.BLUE))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("placement"))
        .help(HohenheimMicrocopy.HELP.of("database_placement"))
        .build());

    /**
     * The shared engine ({@code database_engines.id}) a SHARED record is a logical
     * database on; null for a dedicated record. The binding, never the placement fact:
     * a row is shared because {@link #PLACEMENT} says so, and the hook below keeps the
     * two from disagreeing.
     */
    public static final IntegerField ENGINE_ID = SCHEMA.addField(IntegerField.builder()
        .name("engine_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database_engine"))
        .help(HohenheimMicrocopy.HELP.of("database_engine"))
        .build());

    /** The shared engine relation, declared so an engine delete can correlate its dependents. */
    public static final BelongsTo<DatabaseEngineModel> DATABASE_ENGINE = SCHEMA.addRelation(
        BelongsTo.to(DatabaseEngineModel.class)
            .name("database_engine")
            .localKey(ENGINE_ID)
            .remoteKey(DatabaseEngineModel.ID)
            .build());

    /** Whether this record is a logical database on a shared engine. */
    public static boolean isShared(Row row) {
        return PLACEMENT_SHARED.equals(row.get(PLACEMENT));
    }

    /**
     * A shared database's data is on its shared database server: a dedicated engine row it still owns is the old copy
     * a move onto that server left, never its data.
     */
    @Override
    public boolean rowsHoldNoDataOf(@NonNull Row owner) {
        return isShared(owner);
    }

    /**
     * WHY the last provision or destroy failed, verbatim from the daemon; set beside a
     * {@code failed}/{@code destroy_failed} status and cleared by a successful outcome.
     */
    public static final TextField FAILURE_REASON = SCHEMA.addField(TextField.builder()
        .name("failure_reason")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("failure_reason"))
        .help(HohenheimMicrocopy.HELP.of("database_failure_reason"))
        .filterable(false)
        .build());
    /** The host this database's container runs on: a {@code servers.id} FK, never a name. */
    public static final IntegerField HOST_ID = SCHEMA.addField(IntegerField.builder().name("server_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("server"))
        .help(HohenheimMicrocopy.HELP.of("database_host"))
        .build());
    /**
     * The owner database-count bucket this record's reservation was charged to, stamped by
     * DatabaseQuota at the write that took it; bookkeeping only, never an ownership
     * authority (the InstanceModel.QUOTA_BUCKET note applies unchanged).
     */
    public static final StringField QUOTA_BUCKET = SCHEMA.addField(
        StringField.builder().name("quota_bucket").filterable(false).build());
    /**
     * How many times this record's password was changed (null: never): the credential generation an attached workload
     * compares the generation it was deployed with against (InstanceDatabaseModel.DEPLOYED_GENERATION).
     */
    public static final IntegerField CREDENTIAL_GENERATION = SCHEMA.addField(
        IntegerField.builder().name("credential_generation").filterable(false).build());

    /** @return the record's credential generation, a never-changed password's being 0 */
    public static int credentialGenerationOf(@NonNull Row database) {
        Integer generation = database.get(CREDENTIAL_GENERATION);
        return generation == null ? 0 : generation;
    }

    /**
     * The password a change handed the engine and the record does not hold yet (null: none in flight): written inside
     * the change's claim BEFORE the engine is asked, cleared once the record and the engine agree. A record whose
     * change failed half-way keeps it, so the next use of its credential asks the engine which of the two it admits
     * and adopts this one when it is the engine's.
     */
    public static final StringField PENDING_PASSWORD = SCHEMA.addField(StringField.builder().name("pending_password")
        .secret()
        .encrypted()
        .filterable(false)
        .build());

    /**
     * The storage this database's dumps go to (backup_targets.id), null for the server's default
     * (HohenheimSettings.Database.BACKUP_TARGET); no foreign key: BackupTargetModel's removal hook refuses instead.
     */
    public static final IntegerField BACKUP_TARGET_ID = SCHEMA.addField(IntegerField.builder().name("backup_target_id")
        .nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database_backup_target"))
        .help(HohenheimMicrocopy.HELP.of("database_backup_target"))
        .build());

    /** How many of its dumps this database keeps, null for the server's number (HohenheimSettings.Database). */
    public static final IntegerField DUMPS_KEPT = SCHEMA.addField(IntegerField.builder().name("dumps_kept")
        .nullable(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("database_dumps_kept"))
        .help(HohenheimMicrocopy.HELP.of("database_dumps_kept"))
        .build());

    /**
     * The server this database is being moved to with its app (null: no move under way): stamped before the move
     * makes anything on that server, cleared by the switch or the rollback that ends it (DatabaseServerMoves).
     */
    public static final IntegerField MOVE_SERVER_ID = SCHEMA.addField(IntegerField.builder().name("move_server_id")
        .nullable(true)
        .filterable(false)
        .build());

    /** The shared database server a move of a SHARED database lands on (null: none, or a dedicated database). */
    public static final IntegerField MOVE_ENGINE_ID = SCHEMA.addField(IntegerField.builder().name("move_engine_id")
        .nullable(true)
        .filterable(false)
        .build());

    /**
     * The networks of one's own its engine left when it went to the trash, one name per line (null: none): the
     * database's page says them until it joins a network again, as a restore puts it back on none.
     */
    public static final TextField LEFT_NETWORKS = SCHEMA.addField(TextField.builder()
        .name("left_networks")
        .filterable(false)
        .build());

    /**
     * The extensions its engine's root made in it at create, space-separated, as ManagedDatabase.Engine#extensionsOf
     * reads them; null on a record stored before they were stored, which keeps the list every database had then.
     */
    public static final StringField EXTENSIONS = SCHEMA.addField(StringField.builder()
        .name("extensions")
        .filterable(false)
        .build());

    /**
     * When the alert that no complete dump of the database came in time was told, null while none is told
     * (CheckBackupsDue): what keeps it told once, until a dump made after it clears it.
     */
    public static final DateTimeField BACKUP_OVERDUE_AT = SCHEMA.addField(DateTimeField.builder()
        .name("backup_overdue_at")
        .filterable(false)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());
    public static final DateTimeField DELETED_AT = SCHEMA.addField(DateTimeField.builder().name("deleted_at").build());

    /**
     * A database is in the trash only while it is kept with the app a move to another server took out of service: the
     * behaviour adopts {@link #DELETED_AT} and hides it from every default find, count and updateAll.
     *
     * AIDEV-NOTE: the trash is not a delete. A person's Delete, a failed allocation's compensation and a delete for
     * good of the app it is kept with remove the record for good ({@code SOFT_DELETE.forceDeleteWhere}): a plain model
     * delete would only trash it. A trashed database keeps its name, its logical name and user on its server and its
     * stopped engine, so the readers that guard those ({@link #nameHolder}, DatabaseEngines.heldOn, the reconciler's
     * owners) read it trashed included; it comes back with the app (InstanceDatabaseLinks).
     */
    public static final SoftDeleteBehaviour SOFT_DELETE = SCHEMA.addBehaviour(SoftDeleteBehaviour.create());

    /**
     * Whether a name is one Docker will accept as an object name -- which is also, and not
     * by coincidence, exactly one filesystem path SEGMENT.
     *
     * AIDEV-NOTE: this column had no validator at all while BackupDatabases resolves it
     * straight onto the backup root ({@code backupRoot.resolve(db.name())}), and
     * {@code Path.resolve} with a {@code ../} argument walks OUT of the root -- so the dump
     * and the retention prune (which deletes every file past the newest N in that
     * directory) both landed wherever the name pointed. The rule is Docker's own
     * {@code [a-zA-Z0-9][a-zA-Z0-9_.-]*}: no separator can occur, so no traversal can be
     * spelled, and the name stays usable as a container handle.
     *
     * AIDEV-NOTE: SUPERSEDED 2026-08-08, second half. The two earlier notes both rested on
     * "admin-reachable only" -- that premise is GONE: the /manage databases let a
     * delegated tenant allocate, so this validator is now a tenant boundary and not merely
     * a containment fix. Nothing about the RULE had to change (it already refuses every
     * separator, so no traversal can be spelled by anyone), but two things around it did.
     *
     * First, the name a tenant submits is a LABEL, not the stored name:
     * {@code TenantDatabases.storedNameFor} prefixes it per OWNER, because the stored name
     * is simultaneously the container handle (ControllerScope.KIND_DB), the data volume
     * ({@code DatabaseInstances.dataVolumeOf}) and the backup directory, and it is unique
     * installation-wide -- so an un-namespaced tenant name would deny that label to every
     * other tenant forever and turn the create form into an oracle over their names. The
     * label passes through this validator BEFORE the prefix is added, and the prefix
     * itself is legal here by construction ({@code u<id>-} or {@code o<8 hex>-}).
     *
     * Second, the INSERT-only create (also 2026-08-08) is what stops a create from
     * SEIZING a taken name: it used to converge onto the existing record and remount that
     * record's data volume under attacker-chosen credentials. The refusal is on the stored
     * name verbatim, so it now fires only within one owner's own namespace.
     */
    public static boolean isValidName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char character = name.charAt(i);
            boolean alphanumeric = (character >= 'a' && character <= 'z')
                || (character >= 'A' && character <= 'Z')
                || (character >= '0' && character <= '9');
            if (!alphanumeric && (i == 0 || (character != '_' && character != '.' && character != '-'))) {
                return false;
            }
        }
        return true;
    }

    /** Docker's object-name ceiling, and generous for a directory name. */
    public static final int MAX_NAME_LENGTH = 64;

    /**
     * THE name rule of a database and an engine record, every create lane's and both model hooks'.
     *
     * @param maxLength a lane's tighter ceiling (the tenant label leaves room for its owner prefix)
     * @throws Violations {@code database_name_invalid} on {@code field}
     */
    public static void requireValidName(@NonNull String field, @Nullable Object name, int maxLength) {
        String text = name == null ? "" : String.valueOf(name);
        if (text.length() > maxLength || !isValidName(text)) {
            throw Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of("database_name_invalid"));
        }
    }

    /** @throws Violations {@code database_name_invalid} on {@code field} */
    public static void requireValidName(@NonNull String field, @Nullable Object name) {
        requireValidName(field, name, MAX_NAME_LENGTH);
    }

    static {
        // A row written before M009 carries no placement; it READS as dedicated -- the
        // migration's own rule, applied once at load so no surface (list cell, detail
        // form, filter) ever shows a third, nameless placement.
        SCHEMA.addAfterFindHook(found -> {
            for (Row row : found.getRows()) {
                if (row.get(PLACEMENT) == null) {
                    row.set(PLACEMENT, PLACEMENT_DEDICATED);
                }
            }
        });
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !row.has(NAME.getName())) {
                return;
            }
            Object name = row.get(NAME.getName());
            if (name != null) {
                requireValidName(NAME.getName(), name);
            }
        });
        // A database keeps at least one dump of its own number; none is the server's number, never "keep all".
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            Object kept = row == null || !row.has(DUMPS_KEPT.getName()) ? null : row.get(DUMPS_KEPT.getName());
            if (kept instanceof Number number && number.longValue() < 1) {
                throw Violations.ofField(DUMPS_KEPT.getName(), kept,
                    HohenheimMicrocopy.VIOLATIONS.of("database_dumps_kept_positive"));
            }
        });
        // A managed database always has a concrete host; default the FK at create time
        // so no consumer ever re-invents a "blank means local" spelling.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.get(ID) == null && row.get(HOST_ID) == null) {
                row.set(HOST_ID, HostModel.localHostId());
            }
        });
        // A new record without a placement is dedicated EXPLICITLY, so only rows older
        // than the column ever carry null. The placement/engine invariant itself lives in
        // the server's DatabaseEngineGuards, installed AFTER TenantWrites: a tenant's
        // frozen-field refusal must win over the invariant's, and hook order is
        // registration order.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.get(ID) == null && row.get(PLACEMENT) == null) {
                row.set(PLACEMENT, PLACEMENT_DEDICATED);
            }
        });
        // The storage a database chooses by id has no foreign key (M009_StorageChoices): the choice and a storage's
        // delete serialize on the storages' references, so a delete never leaves a database pointing at nothing.
        // Every save is one transaction so the hold lasts until the row is written.
        SCHEMA.saveAtomically();
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null) {
                BackupTargetModel.refuseGoneChoice(row, BACKUP_TARGET_ID);
            }
        });
        // A database's published host port is recorded in the ledger after the container
        // hands it out (DatabaseService), so the record's death must release it -- see
        // PortLedger.parkClaimsOnRemove. Without this, deleting the record through ANY path
        // other than DatabaseService.destroy leaves the port unclaimable forever.
        PortLedger.parkClaimsOnRemove(SCHEMA);
    }

    /** The database with this unique name, or null if none. */
    public Row findByName(String name) {
        return findFirst(NAME, name);
    }

    /** @return the database holding this unique name, a trashed one included (it keeps its name), or null */
    public @Nullable Row nameHolder(@NonNull String name) {
        return find().withTrashed().noCache().where(NAME.eq(name)).first();
    }

    /** The names a page of databases is shown by, in order: a server reading of who owns each. */
    @FunctionalInterface
    public interface ShownNames {
        @NonNull List<@Nullable String> of(@NonNull List<Row> databases);
    }

    /**
     * The server's {@code TenantDatabases.shownNames}; without it (the browser) a database is titled by its stored name.
     */
    public static final PlatformSeam<ShownNames> SHOWN_NAMES = PlatformSeam.withDefault(ShownNames.class,
        databases -> new ArrayList<>(Collections.nCopies(databases.size(), null)));

    /**
     * A database is titled by the name it is shown by ({@link #SHOWN_NAMES}): a project's by the label it gave, never
     * its stored, owner-prefixed name, so every title surface (its page, a picker, a tool's code and title) says it.
     *
     * @return per row, null where nothing names it, so the pk fallback applies
     */
    @Override
    public @NonNull List<@Nullable String> resolveDisplayTitles(@NonNull List<Row> rows, @Nullable LocaleChain chain,
                                                                @Nullable AccessContext reader) {
        List<@Nullable String> shown = SHOWN_NAMES.require().of(rows);
        List<@Nullable String> titles = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            String name = shown.get(i);
            titles.add(name != null && !name.isBlank() ? name : super.resolveDisplayTitle(rows.get(i), chain));
        }
        return titles;
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("database", "databases", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("database", "databases", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Database"; }

    @Override
    public String getTableName() { return "managed_databases"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Changes named, no values; the quota stamp is the charge hook's bookkeeping, never a change anyone made. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(QUOTA_BUCKET, BACKUP_OVERDUE_AT));
}
