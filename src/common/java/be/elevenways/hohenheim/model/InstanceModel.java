package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hawkeye.common.annotation.HawkeyeFunction;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.SoftDeleteBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.widget.common.arrange.WidgetArrangement;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Stream;

/**
 * A single managed runtime unit (the instance tier's record): one container today,
 * Incus containers and VMs later. The FOURTH consumer of the shared runtime machinery
 * (owner labels, port ledger, reconciler, canonical host key) -- never a parallel
 * authority beside Site, Stack and Database.
 *
 * AIDEV-NOTE: deliberately NO owner_principal_id column -- ownership is grant-derived
 * (HohenheimAccess.sameOwner/manageSubjectsOf over the manage-grant subject set), and a
 * column would be a second authority that drifts the first time a grant changes. The
 * "no fence columns" stance this note originally recorded was superseded when HostLeases
 * landed: CLAIM_FENCE below IS enforced (every outcome write is guarded on it), so it is
 * not the reads-like-enforcement-but-enforces-nothing shape.
 */
public class InstanceModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance");
    /** The instance model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceModel> REF = ModelRef.of(InstanceModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /**
     * THE short code an app is named by in an assistant's tools: "AP12".
     *
     * AIDEV-NOTE: an app a person makes, or a sandbox's key asks as its computer, is refused while no number is left:
     * its code is its folder over SFTP, its name in its archives and on other apps' links ("ap12"), so one that came
     * later would change names already handed out. An app Hohenheim generates (a release, a preview, a database's own)
     * waits for its code: a deploy never needs the master.
     */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "AP").requiredAtBirth(app ->
            app.get(InstanceModel.GENERATED_BY) == null));

    static {
        // Users call it an app, never an instance: the word every assistant tool over it is named by.
        AssistantNoun.declare(MODEL_ID, InstanceModel.class, "app");
    }

    /** {@link #STATUS}: record exists, nothing was ever deployed. */
    public static final String STATUS_CREATED = "created";

    /**
     * {@link #STATUS}: deployed and started, awaiting the template's {@code
     * readiness_line} on the console before it counts as Running (the console
     * readiness matcher). Only instances with a readiness line pass through here.
     */
    public static final String STATUS_STARTING = "starting";

    /** {@link #STATUS}: last deploy reached a running container. */
    public static final String STATUS_RUNNING = "running";

    /** {@link #STATUS}: deliberately stopped (or destroyed under a soft delete). */
    public static final String STATUS_STOPPED = "stopped";

    /** {@link #STATUS}: the last runtime operation failed; the daemon may disagree. */
    public static final String STATUS_ERROR = "error";

    /**
     * {@link #STATUS}: a snapshot or backup capture is in flight (settle-then-refuse:
     * deploy is refused while set, so a concurrent start cannot corrupt the capture).
     */
    public static final String STATUS_CAPTURING = "capturing";

    /**
     * {@link #STATUS}: a restore is replacing this instance's volumes (the Pterodactyl
     * {@code restoring_backup} lesson: a protected status gating power actions).
     */
    public static final String STATUS_RESTORING = "restoring";

    /**
     * {@link #STATUS}: a cold migration is moving this workload to the host named by
     * {@link #MIGRATE_TARGET_ID}. Protected like capture/restore (deploy and stop
     * refuse); {@code InstanceMigrations.recoverInterrupted} settles a row left here
     * by a killed controller.
     */
    public static final String STATUS_MIGRATING = "migrating";

    /**
     * {@link #STATUS}: a destroy's durable intent, written inside its claim once its cleanup is done; only the end
     * (stopped, trashed) remains, which whoever claims the record next writes ({@link InstanceStatus#terminating}).
     */
    public static final String STATUS_DESTROYING = "destroying";

    /**
     * The statuses under which a workload may be ON THE BRIDGE, and therefore the ones an
     * isolation sweep must verify: DERIVED from {@link InstanceStatus#liveGuest}.
     *
     * AIDEV-NOTE: ONE list, because the two isolation sweeps disagreed about it and the
     * disagreement was an oversight rather than a decision ({@code VerifyIncusIsolation}
     * filtered {@code running} alone while its Docker twin filtered running OR starting, and
     * {@code error} was missing from both). The classification and its reasons live on the
     * enum member now; this list only projects it, so a new status cannot slip past the
     * sweeps by not being listed.
     */
    public static final List<String> LIVE_GUEST_STATUSES = InstanceStatus.tokensWhere(InstanceStatus::liveGuest);

    /**
     * The in-flight statuses that refuse another operator operation on this record: the
     * complement of {@link InstanceStatus#operable}, derived.
     *
     * AIDEV-NOTE: {@code InstanceOperationGuard.requireOperable} REFUSES on it (the
     * authority), and the admin surfaces ASK it to state why a control cannot act right
     * now (the affordance). Neither re-spells it.
     */
    public static final List<String> PROTECTED_STATUSES =
        InstanceStatus.tokensWhere(status -> !status.operable());

    /**
     * The statuses under which the RECORD ITSELF still leaves something traffic could
     * reach, and therefore the only ones a site's {@code instance} upstream resolves an
     * address for: DERIVED from {@link InstanceStatus#servable}.
     *
     * AIDEV-NOTE: an ALLOWLIST by construction (an exhaustive switch on the member), so a
     * status added later is unroutable until somebody classifies it -- a new member silently
     * joining the routable set is how a paused workload keeps taking traffic
     * ({@code InstanceUpstreamStalenessTest} still pins it).
     */
    public static final List<String> SERVABLE_STATUSES = InstanceStatus.tokensWhere(InstanceStatus::servable);

    /** The statuses a record is being destroyed in, which a claim finishes: {@link InstanceStatus#terminating}'s. */
    public static final List<String> TERMINATING_STATUSES = InstanceStatus.tokensWhere(InstanceStatus::terminating);

    /**
     * Whether another operator operation may start on this record right now.
     *
     * AIDEV-NOTE: FAILS CLOSED on a stored token no member declares (an ALLOWLIST, where it
     * used to be "not in the protected list", which made every unknown status operable). A
     * null status reads as the field's declared default, {@code created}.
     *
     * @see InstanceStatus#operable
     */
    public static boolean isOperable(@NonNull Row row) {
        String token = row.get(STATUS);
        InstanceStatus status = InstanceStatus.forToken(token == null ? STATUS_CREATED : token);
        return status != null && status.operable();
    }

    /**
     * Whether this record is being destroyed, so a claim of it finishes the destroy; false for an unknown token.
     *
     * @see InstanceStatus#terminating
     */
    public static boolean isTerminating(@NonNull Row row) {
        InstanceStatus status = InstanceStatus.forToken(row.get(STATUS));
        return status != null && status.terminating();
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The form card holding what an app is called and where it runs. */
    public static final String BASICS_GROUP = "basics";

    // User data, NOT localized (names are the user's own words).
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("app_name"))
        .group(BASICS_GROUP)
        .build());

    /**
     * The app's own words, the line under its title; empty reads its template's description (AppOverview.instanceLead).
     * User data, never localized.
     */
    public static final TextField DESCRIPTION = SCHEMA.addField(TextField.builder().name("description")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("description"))
        .help(HohenheimMicrocopy.HELP.of("app_description"))
        .group(BASICS_GROUP)
        .build());

    /**
     * How a manager arranged the cards the app's package draws on its Play tab (zenit-widget's arrangement: order and
     * hidden cards by title), null for the package's own layout. Written only by the arrange operation.
     *
     * AIDEV-NOTE: a column, never a settings key: an admin save rewrites the settings map wholesale and a kind change
     * drops the keys it does not declare, and an arrangement must outlive both.
     */
    public static final TextField CARD_LAYOUT = SCHEMA.addField(WidgetArrangement.field("card_layout"));

    // ONE discriminator: the kind implies the runtime (docker_container now; system_container
    // and vm reserved). Values enumerate the registry live; stored value = "hohenheim:<kind>".
    public static final EnumField KIND = SCHEMA.addField(
        RegistryMemberField.builder("kind")
            .registry(InstanceKindRegistry.REGISTRY)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind"))
            .help(HohenheimMicrocopy.HELP.of("instance_kind"))
            .build());

    // Polymorphic per-kind settings. AIDEV-NOTE: the dynamic (schemaFrom) form entry
    // REWRITES this whole map on every admin save (the SiteModel.SECURITY_REPORT_TOKEN
    // lesson); the instance resource puts back the keys the kind does not declare
    // (InstanceParts.keepUndeclaredSettings) unless the save changes the kind. Anything an
    // edited declared setting must not overwrite still gets a COLUMN, never a key here.
    public static final SchemaField SETTINGS = SCHEMA.addField(
        SchemaField.builder("settings")
            .schemaFrom("kind")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("settings"))
            .build());

    /** @return the row's kind settings as they stand on it, empty when it carries none; never mutate the result */
    public static @NonNull Map<String, Object> settingsOf(@Nullable Row instance) {
        return instance != null ? RawValues.map(instance.get(SETTINGS)) : Map.of();
    }

    /** @return the instance's display name, "null" for a row without one */
    public static @NonNull String nameOf(@NonNull Row instance) {
        return String.valueOf((Object) instance.get(NAME));
    }

    /**
     * Groups the rows whose instance, the one {@code instanceId} names, is live, every instance read in one query; a
     * row whose instance is gone is left out.
     *
     * @return each {@code key} of a row and its instance to the {@code value}s of its rows, both in row order
     */
    public static <K, V> @NonNull Map<K, List<V>> groupedLive(@NonNull List<Row> rows, @NonNull IntegerField instanceId,
                                                             @NonNull BiFunction<Row, Row, K> key,
                                                             @NonNull BiFunction<Row, Row, V> value) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row row : rows) {
            ids.add(row.get(instanceId));
        }
        Map<Integer, Row> live = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Row instance : Models.get(InstanceModel.class).find().where(ID.in(ids)).all()) {
                live.put(instance.get(ID), instance);
            }
        }
        Map<K, List<V>> grouped = new LinkedHashMap<>();
        for (Row row : rows) {
            Row instance = live.get(row.get(instanceId));
            if (instance != null) {
                grouped.computeIfAbsent(key.apply(row, instance), any -> new ArrayList<>())
                    .add(value.apply(row, instance));
            }
        }
        return grouped;
    }

    // The host FK (servers.id). Every write folds through HostModel.canonicalHostId
    // (the beforeValidate hook below) -- never a re-spelling; null means the local daemon.
    public static final IntegerField HOST_ID = SCHEMA.addField(
        IntegerField.builder().name("server_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("server"))
            .group(BASICS_GROUP)
            .build());

    public static final EnumField STATUS = SCHEMA.addField(statusField());

    /** The status field, one value per {@link InstanceStatus} member and nothing else. */
    private static EnumField statusField() {
        EnumField.Builder builder = EnumField.builder("status");
        for (InstanceStatus status : InstanceStatus.values()) {
            builder.value(status.token(), v -> v.displayName(status.displayName()).icon(status.icon())
                .label(status.label()).color(status.color()));
        }
        return builder.defaultValue(STATUS_CREATED).label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("status")).build();
    }

    /** {@link #INSTALL_STATE}: this instance has no install lifecycle (no template step). */
    public static final String INSTALL_NONE = "none";

    /** {@link #INSTALL_STATE}: the template declares an install step that has not run yet. */
    public static final String INSTALL_PENDING = "pending";

    /** {@link #INSTALL_STATE}: an install/reinstall is in flight (or was interrupted mid-run). */
    public static final String INSTALL_INSTALLING = "installing";

    /** {@link #INSTALL_STATE}: the template's install step completed. */
    public static final String INSTALL_INSTALLED = "installed";

    /** {@link #INSTALL_STATE}: the install step failed; retry re-runs it, variables untouched. */
    public static final String INSTALL_FAILED = "failed";

    /**
     * The template this instance was created from (instance_templates.id), or null for a
     * template-less instance. Together with the settings image it is what
     * InstanceImagePolicy judges: a tenant instance either carries an APPROVED template's
     * image or its actor holds {@code image_any}.
     */
    public static final IntegerField TEMPLATE_ID = SCHEMA.addField(
        IntegerField.builder().name("template_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("template"))
            .build());

    /**
     * The name players type to reach this game server, whose A/AAAA and SRV records live in the managed zone that
     * covers it; null for none. Written only through GameAddresses, an operator act (M013).
     */
    public static final StringField GAME_ADDRESS = SCHEMA.addField(
        StringField.builder().name("game_address")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_address"))
            .help(HohenheimMicrocopy.HELP.of("game_address"))
            .placeholder("mc.example.com")
            .build());

    /**
     * The runtime image ("yolk") a workspace or application runs inside.
     *
     * AIDEV-NOTE: a COLUMN and not a settings key for the TEMPLATE_ID reason above -- the
     * dynamic settings form entry rewrites the whole map on every admin save -- and
     * because the runtime-image picker must narrow the HOST offer (an image with no
     * incus_image cannot land on an Incus host), which a key inside the polymorphic map
     * cannot be joined on.
     */
    public static final IntegerField RUNTIME_IMAGE_ID = SCHEMA.addField(
        IntegerField.builder().name("runtime_image_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("runtime_image"))
            .help(HohenheimMicrocopy.HELP.of("instance_runtime_image"))
            .group(BASICS_GROUP)
            .build());

    /**
     * Durable install/reinstall state -- a COLUMN, not a settings key, because the
     * dynamic settings form entry rewrites the whole map on every admin save. An
     * interrupted run leaves {@code installing} behind as evidence; retry resumes it.
     */
    public static final EnumField INSTALL_STATE = SCHEMA.addField(EnumField.builder("install_state")
        .value(INSTALL_NONE, v -> v.displayName("None")
            .label(HohenheimMicrocopy.INSTALL_STATE.of("none")).color(ColorHue.GRAY))
        .value(INSTALL_PENDING, v -> v.displayName("Install pending").icon("clock")
            .label(HohenheimMicrocopy.INSTALL_STATE.of("pending")).color(ColorHue.ORANGE))
        .value(INSTALL_INSTALLING, v -> v.displayName("Installing").icon("hourglass-half")
            .label(HohenheimMicrocopy.INSTALL_STATE.of("installing")).color(ColorHue.BLUE))
        .value(INSTALL_INSTALLED, v -> v.displayName("Installed").icon("circle-check")
            .label(HohenheimMicrocopy.INSTALL_STATE.of("installed")).color(ColorHue.GREEN))
        .value(INSTALL_FAILED, v -> v.displayName("Install failed").icon("circle-exclamation")
            .label(HohenheimMicrocopy.INSTALL_STATE.of("install_failed")).color(ColorHue.RED))
        .defaultValue(INSTALL_NONE)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("install_state")).build());

    /**
     * Whether an {@link #INSTALL_STATE} member is worth SHOWING as a badge.
     *
     * AIDEV-NOTE: it lives HERE, beside the vocabulary it classifies, because the two
     * presenters (the fleet list's status subtext and InstanceOverview's state band)
     * must answer identically -- and because adding a member is then ONE edit. The switch
     * has no enum to be exhaustive over (the vocabulary is String constants), so
     * AdminUiSurfaceTest.everyInstallStateMemberIsClassified pins the declared key set for
     * EXACT equality: a sixth member fails the build until a human has classified it.
     *
     * AIDEV-NOTE: {@link #INSTALL_NONE} is the overwhelming majority -- a badge nearly
     * every record carries tells an operator nothing -- and a null column is the same
     * absence. Everything else is a state an operator can act on and stays visible with
     * its declared colour. An UNDECLARED stored key is SHOWN: hiding a state nobody
     * classified is how a stuck install becomes invisible, so the unknown case degrades
     * towards saying too much rather than too little.
     */
    @HawkeyeFunction(
        name = "notable",
        namespace = "InstallState",
        description = "Whether an instance's install state says something worth a badge"
    )
    public static boolean isNotableInstallState(@Nullable Object state) {

        if (state == null) {
            return false;
        }

        return switch (String.valueOf(state)) {
            case INSTALL_NONE -> false;
            case INSTALL_PENDING, INSTALL_INSTALLING, INSTALL_INSTALLED, INSTALL_FAILED -> true;
            default -> true;
        };
    }

    /** {@link #CRASH_POLICY}: an unexpected exit stamps Stopped and nothing restarts. */
    public static final String CRASH_NONE = "none";

    /**
     * {@link #CRASH_POLICY}: ANY exit not preceded by an observed stop (command or
     * operator stop) is a crash -- clean exit code included, the game-template default
     * -- and the console watcher redeploys it, flap-protected.
     */
    public static final String CRASH_RESTART = "restart";

    /**
     * The policy a workload gets unless someone chooses otherwise: restart, as the Node
     * original restarted every app after a crash. Flap protection still suspends restarts
     * after a crash loop ({@code InstanceConsoles.flapExceeded}).
     */
    public static final String CRASH_DEFAULT = CRASH_RESTART;

    /**
     * What happens when the workload exits without an observed stop. A restart-policy
     * workload is watched through its console (an immediate restart); one nothing watches
     * is caught by {@code InstanceStatusReconciler} at sweep cadence, so an unwatched
     * crash and a host reboot are restarted too.
     */
    public static final EnumField CRASH_POLICY = SCHEMA.addField(EnumField.builder("crash_policy")
        .value(CRASH_NONE, v -> v.displayName("None")
            .label(HohenheimMicrocopy.CRASH_POLICY.of("none")).color(ColorHue.GRAY))
        .value(CRASH_RESTART, v -> v.displayName("Restart on crash").icon("rotate")
            .label(HohenheimMicrocopy.CRASH_POLICY.of("restart")).color(ColorHue.GREEN))
        .defaultValue(CRASH_DEFAULT)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("crash_policy"))
        .help(HohenheimMicrocopy.HELP.of("crash_policy"))
        .build());

    /** Tail of the failed install run's output (operator diagnosis; cleared on success). */
    public static final TextField INSTALL_ERROR = SCHEMA.addField(
        TextField.builder().name("install_error").filterable(false).build());

    /** The backup target (backup_targets.id) exports of this instance are written to. */
    public static final IntegerField BACKUP_TARGET_ID = SCHEMA.addField(
        IntegerField.builder().name("backup_target_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance_backup_target"))
            .build());

    /**
     * The environment (environments.id) grouping this instance, or null. GROUPING
     * only, never authority: ownership stays grant-derived, and the ProjectGuards
     * write hook refuses an environment whose project does not OWN this instance --
     * so the grouping can never disagree with the grants.
     */
    public static final IntegerField ENVIRONMENT_ID = SCHEMA.addField(
        IntegerField.builder().name("environment_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("environment"))
            .group(BASICS_GROUP)
            .build());

    /**
     * The app (instances.id of a {@code hohenheim:application}) whose serving release's image this Docker container
     * runs, or null for a container with an image of its own.
     *
     * AIDEV-NOTE: a real column, never a settings key, for the reason SiteModel gives: a key inside the polymorphic
     * settings map is invisible to the reverse lookup, the delete guard and the tenant scope. Operator-only: it is not
     * in TenantWrites' instance whitelist, and AppImageFollowers' write hook refuses a tenant create that places it.
     * Nothing is copied from the app: every create resolves what the app serves at that moment
     * (InstanceService.resolve), so nothing can drift. No relation and no foreign key, like environment_id.
     */
    public static final IntegerField IMAGE_APP_ID = SCHEMA.addField(
        IntegerField.builder().name("image_app_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image_from_app"))
            .help(HohenheimMicrocopy.HELP.of("image_from_app")
                .withArg("seconds", InstanceKindFields.STOP_GRACE_SECONDS))
            .build());

    /**
     * The quota bucket this record's reservation was CHARGED to (stamped by the
     * reserve hook, read back by the release on the soft-delete transition).
     *
     * AIDEV-NOTE: bookkeeping of the reservation, NEVER an ownership authority --
     * ownership stays grant-derived (HohenheimAccess.manageSubjectsOf). Grants added
     * after create move ownership without moving this column; releasing against the
     * CHARGED bucket instead of the current derivation is what keeps the ledger's
     * counts exact when they drift apart.
     */
    public static final StringField QUOTA_BUCKET = SCHEMA.addField(
        StringField.builder().name("quota_bucket").filterable(false).build());

    /**
     * The memory (MB) booked for this workload on its HOST's capacity bucket, stamped by
     * InstanceCapacity at the write that took it.
     *
     * AIDEV-NOTE: the same stamp-and-release-the-stamp discipline as QUOTA_BUCKET, for the
     * same reason: settings change, and a release recomputed from the CURRENT settings
     * would hand back a different number than was taken and drift the host budget every
     * edit. A migration moves this charge between host buckets rather than re-deriving it.
     */
    public static final IntegerField CAPACITY_MB = SCHEMA.addField(
        IntegerField.builder().name("capacity_mb").filterable(false).byteSize(ByteUnit.MEGABYTE).build());

    /**
     * The memory (MB) booked for this workload against its OWNER's memory budget, stamped
     * by InstanceQuota at the write that took it.
     *
     * AIDEV-NOTE: a SECOND amount stamp beside CAPACITY_MB, deliberately not shared with it: it books the app's
     * MAXIMUM, CAPACITY_MB its RESERVED amount (equal while the app states no reservation). CAPACITY_MB is 0 (or
     * absent) whenever the row has no host -- a hostless instance books nothing on any
     * machine, but it still declares memory its owner is charged for. Reading the host
     * stamp for the owner release would hand back 0 for exactly those rows and lock the
     * owner out one workload at a time, which is the accounting drift both stamps exist to
     * prevent.
     */
    public static final IntegerField QUOTA_MEMORY_MB = SCHEMA.addField(
        IntegerField.builder().name("quota_memory_mb").filterable(false).byteSize(ByteUnit.MEGABYTE).build());

    /**
     * The owner disk-GB bucket this workload's ROOT disk reservation was charged to,
     * stamped by InstanceRootDiskQuota at the write that took it.
     *
     * AIDEV-NOTE: only the BUCKET is stamped, not the amount -- unlike CAPACITY_MB. The
     * charged amount IS {@code settings.root_disk_gb}, and every write reconciles the
     * delta between the stored and the staged value, so the two cannot drift apart. The
     * bucket can: grants move ownership without touching the row.
     */
    public static final StringField ROOT_DISK_BUCKET = SCHEMA.addField(
        StringField.builder().name("root_disk_bucket").filterable(false).build());

    /**
     * OBSERVED root-disk bytes in use, stamped by the disk sweeper.
     *
     * AIDEV-NOTE: NULL means NOT MEASURED, never empty. Only a driver implementing
     * {@code RootDiskUsageSupport} stamps these -- Docker enforces no root quota and
     * measures none, so its instances keep null forever and every consumer must read null
     * as "no news" instead of computing a percentage from zeros.
     */
    public static final LongField DISK_USED_BYTES = SCHEMA.addField(
        LongField.builder("disk_used_bytes").filterable(false).byteSize(ByteUnit.BYTE).build());

    /** The ENFORCED root-disk ceiling the daemon reports, or 0 when there is none. */
    public static final LongField DISK_LIMIT_BYTES = SCHEMA.addField(
        LongField.builder("disk_limit_bytes").filterable(false).byteSize(ByteUnit.BYTE).build());

    /** When the two figures above were last observed; null while never measured. */
    public static final DateTimeField DISK_OBSERVED_AT = SCHEMA.addField(
        DateTimeField.builder().name("disk_observed_at").build());

    /**
     * When a runtime last CONFIRMED {@link #STATUS} against the daemon; null while it
     * never did.
     *
     * AIDEV-NOTE: this is what makes the status badge honest rather than merely stored.
     * {@code STATUS} is stamped by whichever operation last settled and then stands
     * unchanged forever -- a workload that died an hour after its deploy still reads
     * {@code running}. Only {@code InstanceStatusReconciler} writes this column, and only
     * when the daemon actually ANSWERED: an unreachable host stamps nothing, so "I could
     * not ask" can never be read as "I checked and it is fine".
     */
    public static final DateTimeField STATUS_OBSERVED_AT = SCHEMA.addField(
        DateTimeField.builder().name("status_observed_at").build());

    /**
     * When the status reconciler first observed the workload KILLED (out of memory) inside a
     * container the daemon still reports running; null while no such kill is known.
     *
     * AIDEV-NOTE: the one stored form of {@code WorkloadLiveness.WORKLOAD_DEAD}, so the
     * dashboard can name an OOM-killed database engine without a per-render daemon call.
     * Only {@code InstanceStatusReconciler} sets it, and only on a daemon answer; every
     * operation status stamp ({@code InstanceOperationGuard.stamp}) clears it, because a
     * deploy, stop or restart replaces the container that carried the kill. A kill that
     * survives an operation is observed again by the next sweep.
     */
    public static final DateTimeField WORKLOAD_KILLED_AT = SCHEMA.addField(
        DateTimeField.builder().name("workload_killed_at").build());

    /**
     * What last stopped the workload with an error: the path of its cause verb ({@code workload_exited}), or
     * {@code reconciled} for a record whose only fact is the reconciler's correction from before causes were recorded
     * (2026-10-08, converted by M017); null while none was stamped.
     *
     * AIDEV-NOTE: health reads THIS row, never the activity log (folio-history-DESIGN-v3.2 G.7): the log may be
     * pruned and stops carrying prose. Written by InstanceOperationGuard's ERROR stamps, in the same statement as the
     * status, and by its stampDestroyUnfinished on a record left {@code destroying} whose end failed too often (cause
     * {@code destroy_unfinished}); a later status leaves it, since only an ERROR status, and a destroying one for that
     * cause alone, reads it. A plain string, never rendered: the verb vocabulary is its home, and
     * {@link #stoppageCauseOf} reads an unknown key as none.
     */
    public static final StringField STOPPAGE_CAUSE = SCHEMA.addField(
        StringField.builder().name("stoppage_cause").filterable(false).build());

    /** The first line of the stoppage's own detail: an exit code or a failure's message, as its cause declares. */
    public static final TextField STOPPAGE_DETAIL = SCHEMA.addField(
        TextField.builder().name("stoppage_detail").filterable(false).build());

    /** When {@link #STOPPAGE_CAUSE} was stamped. */
    public static final DateTimeField STOPPAGE_AT = SCHEMA.addField(
        DateTimeField.builder().name("stoppage_at").build());

    /**
     * Why no automatic restart followed the stoppage, a {@link HohenheimActivityAction.RestartWithheld} in lower case
     * ({@link #keyOf}); never rendered, read through {@link #restartWithheldOf}.
     *
     * AIDEV-NOTE: stored rather than read off the cause verb because a converted correction ({@code reconciled})
     * withholds by crash loop or by policy, which its verb cannot say.
     */
    public static final StringField RESTART_WITHHELD = SCHEMA.addField(
        StringField.builder().name("restart_withheld").filterable(false).build());

    /**
     * When Hohenheim last started this workload: the deploy's outcome stamp sets it, a failed start clears it (the
     * start it named is not what runs now); null while no start is known.
     *
     * AIDEV-NOTE: a restart the container runtime does on its own (Docker's restart policy) writes nothing here.
     */
    public static final DateTimeField STARTED_AT = SCHEMA.addField(
        DateTimeField.builder().name("started_at").build());

    /**
     * The RESOLVED image identity the workload actually runs (incus: the image
     * fingerprint behind {@code volatile.base_image}), recorded at deploy. A mutable
     * alias is not a deployment identity: recreating an absent workload uses this pin,
     * and the pin is cleared when the DECLARED image changes (HohenheimWriteHooks).
     */
    public static final StringField IMAGE_FINGERPRINT = SCHEMA.addField(
        StringField.builder().name("image_fingerprint").filterable(false).build());

    /**
     * Attribution of an instance a PRODUCT TIER authored (the GeneratedRows discipline
     * shared with generated DNS records and instance config files): {@code generated_by}
     * is the source token ({@code "site"}), {@code generated_for_model}/{@code _for_id}
     * name the OWNING product record. Attributed instances are the lowered runtime
     * resources of that record -- managed exclusively through its own surface, refused
     * read-only everywhere else by the installGuards write funnel, and excluded from the
     * standalone instance UI/API so no second UI exists over the same records.
     */
    public static final StringField GENERATED_BY = SCHEMA.addField(
        StringField.builder().name("generated_by").filterable(false).build());

    /** Model id of the owning product record ({@code hohenheim:site}). */
    public static final StringField GENERATED_FOR_MODEL = SCHEMA.addField(
        StringField.builder().name("generated_for_model").filterable(false).build());

    /** Primary key of the owning record inside {@link #GENERATED_FOR_MODEL}. */
    public static final IntegerField GENERATED_FOR_ID = SCHEMA.addField(
        IntegerField.builder().name("generated_for_id").build());

    public static final DateTimeField GENERATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("generated_at").build());

    /** {@link #RUNTIME_ROLE}: the release that answers for its owner's traffic. */
    public static final String ROLE_SERVING = "serving";

    /** {@link #RUNTIME_ROLE}: a release being deployed/probed; not yet trusted with traffic. */
    public static final String ROLE_CANDIDATE = "candidate";

    /** {@link #RUNTIME_ROLE}: a superseded release RETAINED as the rollback target. */
    public static final String ROLE_RETIRED = "retired";

    /**
     * Which release of its owner this instance is (health-gated releases). A
     * standalone instance is trivially its own serving release, which the default states;
     * only site-attributed rows ever carry the other two values, written exclusively by
     * SiteReleases inside the GeneratedRows system scope.
     */
    public static final EnumField RUNTIME_ROLE = SCHEMA.addField(EnumField.builder("runtime_role")
        .value(ROLE_SERVING, v -> v.displayName("Serving").icon("circle-play")
            .label(HohenheimMicrocopy.RUNTIME_ROLE.of("serving")).color(ColorHue.GREEN))
        .value(ROLE_CANDIDATE, v -> v.displayName("Candidate").icon("stethoscope")
            .label(HohenheimMicrocopy.RUNTIME_ROLE.of("candidate")).color(ColorHue.BLUE))
        .value(ROLE_RETIRED, v -> v.displayName("Retired").icon("box-archive")
            .label(HohenheimMicrocopy.RUNTIME_ROLE.of("retired")).color(ColorHue.GRAY))
        .defaultValue(ROLE_SERVING)
        .build());

    /**
     * Whether a release in this role is ever started again.
     *
     * A retired release's container is stopped for good: a rollback boots a fresh candidate from its spec and never
     * starts the retired one again.
     *
     * @return false only for {@link #ROLE_RETIRED}; an unknown role starts again (fails closed)
     */
    public static boolean roleStartsAgain(@Nullable String role) {
        return !ROLE_RETIRED.equals(role);
    }

    /**
     * Whether the crash policy restarts a crashed release in this role: never a candidate, whose fate is the release
     * engine's health gate, nor a retired one, which never starts again.
     *
     * AIDEV-NOTE: a candidate restarted by its crash policy was redeployed again and again under the gate's probe,
     * which then judged a container that was not the one it created; the gate refuses it on its first crash instead.
     *
     * @return false for {@link #ROLE_CANDIDATE} and {@link #ROLE_RETIRED}
     */
    public static boolean roleRestartsOnCrash(@Nullable String role) {
        return roleStartsAgain(role) && !ROLE_CANDIDATE.equals(role);
    }

    /**
     * Whether a release in this role books workload memory on its host and owner: only one that starts again
     * ({@link #roleStartsAgain}), since booking a retired one only kept memory from workloads that could run.
     */
    public static boolean roleHoldsMemory(@Nullable String role) {
        return roleStartsAgain(role);
    }

    /**
     * The fence of the operation claim that holds the record (InstanceOperationLock over
     * core ClaimedRows): stamped when an operation takes the record, and every runtime-
     * outcome write is conditional on it ({@code claim_fence = :claimFence}); a stale
     * holder's write matches ZERO rows, and zero rows is a hard failure, never a shrug
     * (InstanceOperationGuard).
     */
    public static final LongField CLAIM_FENCE = SCHEMA.addField(
        LongField.builder("claim_fence").filterable(false).build());

    /**
     * The destination host (servers.id) of an in-flight cold migration; null outside
     * one. Together with {@link #HOST_ID} this makes an interrupted migration
     * settleable without a scan: the record's host is the data authority until the
     * one-statement handoff repoints it, so recovery either rolls the copy on this
     * host back or completes the handoff -- never both, never neither.
     */
    public static final IntegerField MIGRATE_TARGET_ID = SCHEMA.addField(
        IntegerField.builder().name("migrate_target_id").filterable(false).build());

    /**
     * The memory (MB) the open migration window reserved on {@link #MIGRATE_TARGET_ID},
     * stamped by the same fenced statement that opens the window and cleared by the
     * statement that settles it.
     *
     * AIDEV-NOTE: a THIRD amount stamp, and it exists because the settle used to
     * RECOMPUTE the amount from {@link #CAPACITY_MB} at settle time. A migration window
     * is minutes long; anything that moves the row's booked amount inside it (a CMS
     * footprint edit before the rebook hook refused those, a kind-footprint change
     * across an upgrade) made the settle release a different number than the window
     * reserved -- and an over-release CLAMPS the destination bucket to zero, wiping
     * every other workload's charge on that host. Both settle halves release exactly
     * this stamp; the forward handoff also re-stamps CAPACITY_MB from it, because after
     * the handoff this IS what the destination bucket holds for the row.
     */
    public static final IntegerField MIGRATE_RESERVED_MB = SCHEMA.addField(
        IntegerField.builder().name("migrate_reserved_mb").filterable(false).byteSize(ByteUnit.MEGABYTE).build());

    /**
     * The controller identity of the server of the cluster this app is moving to, and moved to once it sits in this
     * server's trash; null outside a move between servers (cluster AppMoves).
     *
     * AIDEV-NOTE: the in-flight fact of a move between servers, as {@link #MIGRATE_TARGET_ID} is a host migration's:
     * stamped with {@link #STATUS_MIGRATING} before anything leaves for the other server, so a restart settles the move
     * from it (asked of the other server: landed, or nothing kept there). Kept on the trashed record, which then
     * refuses to be restored here: its code lives on that server now.
     */
    public static final StringField MOVE_TO = SCHEMA.addField(
        StringField.builder().name("move_to").filterable(false).build());

    /** The name of the server in {@link #MOVE_TO}, as the move's words say it. */
    public static final StringField MOVE_TO_NAME = SCHEMA.addField(
        StringField.builder().name("move_to_name").filterable(false).build());

    /** Whether the app ran when its move between servers began, so a move taken back starts it again. */
    public static final BooleanField MOVE_RESTART = SCHEMA.addField(BooleanField.builder("move_restart")
        .defaultValue(false).filterable(false).build());

    /**
     * On the server an app moves to: the controller identity of the server it comes from, from the record's insert
     * until the landing's own transaction ends it; a record a restart finds still holding it never finished landing.
     */
    public static final StringField MOVE_FROM = SCHEMA.addField(
        StringField.builder().name("move_from").filterable(false).build());

    /**
     * On the server an app moved to: the controller identity of the server it came from, kept after its landing, so
     * this server tells how that move ended to that server alone.
     */
    public static final StringField MOVED_FROM = SCHEMA.addField(
        StringField.builder().name("moved_from").filterable(false).build());

    /**
     * The way back an in-place restore of a whole guest or of named volumes keeps (a daemon-side snapshot's name or a
     * controller folder), from before its first step that changes the app until it ended in this process; null for
     * a restore of folders alone, whose way back is in {@link #RESTORE_MADE}.
     */
    public static final StringField RESTORE_WAY_BACK = SCHEMA.addField(
        StringField.builder().name("restore_way_back").filterable(false).build());

    /**
     * The status that restore hands the record back in, and whether it starts it again: how it ran before. Set for
     * every in-place restore's span: a record a restart finds holding it is put back or settled (InstanceSnapshots).
     */
    public static final StringField RESTORE_SETTLED = SCHEMA.addField(
        StringField.builder().name("restore_settled").filterable(false).build());
    public static final BooleanField RESTORE_RESTART = SCHEMA.addField(BooleanField.builder("restore_restart")
        .defaultValue(false).filterable(false).build());

    /** The backup that restore took of the guest just before, the way back once its own is gone. */
    public static final IntegerField RESTORE_BACKUP_ID = SCHEMA.addField(
        IntegerField.builder().name("restore_backup_id").filterable(false).build());

    /**
     * Whether that restore's data is to be put back from its way back: set before a put back begins and kept when it
     * fails, so the app is held and a restart puts it back (InstanceSnapshots.settleInterruptedRestore).
     */
    public static final BooleanField RESTORE_PUT_BACK = SCHEMA.addField(BooleanField.builder("restore_put_back")
        .defaultValue(false).filterable(false).build());

    /**
     * Whether a backup's capture stopped the running workload for its snapshot and owes it its start: set before the
     * stop, cleared once the start was tried; a record a restart of Hohenheim finds holding it is started again
     * (InstanceService.settleInterrupted), one stopped before its backup never holds it.
     */
    public static final BooleanField CAPTURE_RESTART = SCHEMA.addField(BooleanField.builder("capture_restart")
        .defaultValue(false).filterable(false).build());

    /**
     * A new app a restore or a copy makes, from its insert until it landed; a record a restart finds still landing
     * never finished and is taken back whole (InstanceBackups.takeBackUnlanded). A move's arrival has its own mark
     * ({@link #MOVE_FROM}).
     */
    public static final BooleanField LANDING = SCHEMA.addField(BooleanField.builder("landing")
        .defaultValue(false).filterable(false).build());

    /**
     * What a landing copy made at its server, one line each, noted before the request that makes it; a take-back
     * removes exactly these and touches nothing else there (LandingJournal). Null for a landing that keeps no journal.
     */
    public static final TextField LANDING_MADE = SCHEMA.addField(TextField.builder().name("landing_made")
        .filterable(false).build());

    /**
     * What that in-place restore keeps of the folders and named volumes it replaces beside its way back, one line
     * each, written before the first of them changes: a restart puts them back from it with the machine
     * (InstanceSnapshots, RecordJournal's format). Null outside one.
     */
    public static final TextField RESTORE_MADE = SCHEMA.addField(TextField.builder().name("restore_made")
        .filterable(false).build());

    /**
     * What a new app restored from a backup waits for before its first start, as RestoreWaits wrote it: the databases
     * the app it came from used and its own variables naming a managed database; null for every other app and once a
     * person's deploy started it.
     *
     * AIDEV-NOTE: while it stands, nothing but a person's deploy starts the app (DeployStartPolicy): a restored app
     * never starts by itself against the database of the app it came from (RB2, 2026-12-17).
     */
    public static final TextField RESTORE_WAITS = SCHEMA.addField(TextField.builder().name("restore_waits")
        .filterable(false).build());

    /**
     * On the server an app moved away from: until when the proxy here forwards the moved app's addresses to the server
     * it runs on, kept on the record it left in the trash; null when it forwards nothing (cluster MoveForwards).
     *
     * AIDEV-NOTE: a forward is routing: a save that writes it rebuilds the proxy's routes (ProxyReloadHooks), and a
     * moment past it routes nothing even before the scheduled end clears it (RouteEntry.acceptsListener).
     */
    public static final DateTimeField FORWARD_UNTIL = SCHEMA.addField(
        DateTimeField.builder().name("forward_until").filterable(false).build());

    /** The public address the forward in {@link #FORWARD_UNTIL} dials the server the app runs on at. */
    public static final StringField FORWARD_TO = SCHEMA.addField(
        StringField.builder().name("forward_to").filterable(false).build());

    /**
     * When the alert that no complete backup of the app came in time was told, null while none is told
     * (CheckBackupsDue): what keeps it told once, until a backup made after it clears it.
     */
    public static final DateTimeField BACKUP_OVERDUE_AT = SCHEMA.addField(
        DateTimeField.builder().name("backup_overdue_at").filterable(false).build());

    /**
     * A person's statement that the app needs no backup: an app that holds data (kept folders, or a disk of its own)
     * and has no schedule backing it up is then not counted among those that should have one
     * (InstanceAttention.unscheduledApps).
     */
    public static final BooleanField BACKUP_NOT_NEEDED = SCHEMA.addField(BooleanField.builder("backup_not_needed")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("backup_not_needed"))
        .help(HohenheimMicrocopy.HELP.of("backup_not_needed"))
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());
    public static final DateTimeField DELETED_AT = SCHEMA.addField(DateTimeField.builder().name("deleted_at").build());

    /**
     * Whether the source repository URL was last set by the system tier ({@code hohenheim.admin.system} or declared
     * system work), the one fact that lets an operator-owned instance clone a local source path; never written by a
     * form, only by OperatorTrustedWrites' write hook.
     *
     * AIDEV-NOTE: reach is decided by WHO SET the target, not only by ownership at fetch time:
     * ownership changes where no write hook sees it (a revoked grant, a deleted tenant, a cascade), so a target a
     * tenant or delegate set stays unmarked and is never dialled with any-address reach after the record becomes
     * operator-owned. M011 marked every row stored before the rule.
     */
    public static final BooleanField TARGET_TRUSTED = SCHEMA.addField(BooleanField.builder("target_trusted")
        .defaultValue(false)
        .build());

    /**
     * The configuration a machine imported from a Proxmox container backup carried, its own section as the backup
     * held it, so its read says what was taken over from it and what not (ProxmoxContainerConfig); null for any other.
     */
    public static final TextField IMPORTED_CONFIG = SCHEMA.addField(TextField.builder().name("imported_config")
        .filterable(false).build());

    /**
     * The old anonymous volumes a remake of the app's container kept rather than remove unread (a path a named volume
     * now covers, or one its image no longer declares), one {@code <server>\t<volume>\t<path>} line each; null for none
     * (KeptOldVolumes). Removed by the app's own removal of them or its delete with its data.
     */
    public static final TextField OLD_VOLUMES = SCHEMA.addField(TextField.builder().name("old_volumes")
        .filterable(false).build());

    /**
     * The app this record is a computer of (a sandbox of the computer tier its key made); null for every record an
     * operator or tenant made. Cleared when the app's row is removed for good, by which time its computers are gone.
     */
    public static final IntegerField OWNER_APP_ID = SCHEMA.addField(IntegerField.builder().name("owner_app_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("owner_app"))
        .filterable(false).build());

    /**
     * The columns only an operation holding the record's claim writes, through InstanceOperationGuard's fenced
     * statements: a configuration save of an existing record never carries them.
     *
     * AIDEV-NOTE: a loaded row carries these as they were at load time, and a whole-row save writes every present
     * column predicated on the primary key alone, so a config writer used to put back a status an operation had moved
     * on from and the claim fence it had replaced, which let the old holder's late writes match again.
     * A column a new fenced stamp writes belongs here.
     */
    public static final List<Field<?, ?>> OPERATION_OWNED = List.of(CLAIM_FENCE, STATUS, STATUS_OBSERVED_AT,
        WORKLOAD_KILLED_AT, INSTALL_STATE, INSTALL_ERROR, RUNTIME_ROLE, IMAGE_FINGERPRINT, MIGRATE_TARGET_ID,
        MIGRATE_RESERVED_MB, STOPPAGE_CAUSE, STOPPAGE_DETAIL, STOPPAGE_AT, RESTART_WITHHELD, STARTED_AT,
        RESTORE_WAY_BACK, RESTORE_SETTLED, RESTORE_RESTART, RESTORE_BACKUP_ID, RESTORE_PUT_BACK, LANDING, LANDING_MADE,
        RESTORE_MADE, OLD_VOLUMES, CAPTURE_RESTART);

    /**
     * The {@link #OPERATION_OWNED} columns a change records: every create carried their first values, and a
     * configuration save that changes the image clears the pin ({@code InstanceImagePin}).
     */
    public static final List<Field<?, ?>> RECORDED_OPERATION_STATE = List.of(STATUS, INSTALL_STATE, RUNTIME_ROLE,
        IMAGE_FINGERPRINT);

    /**
     * @return the verb whose stoppage this record's ERROR status is, null when none is stored or the stored key names
     *         no verb that records one
     */
    public static @Nullable HohenheimActivityAction stoppageCauseOf(@NonNull Row row) {
        String stored = row.get(STOPPAGE_CAUSE);
        for (HohenheimActivityAction action : HohenheimActivityAction.values()) {
            if (recordsStoppage(action) && action.id().getPath().equals(stored)) {
                return action;
            }
        }
        return null;
    }

    /** @return why no restart followed the stored stoppage; NONE when none is stored or the key is unknown */
    public static HohenheimActivityAction.@NonNull RestartWithheld restartWithheldOf(@NonNull Row row) {
        HohenheimActivityAction.RestartWithheld known = StoredEnum.fromStored(
            HohenheimActivityAction.RestartWithheld.values(), InstanceModel::keyOf, row.get(RESTART_WITHHELD),
            "restart withheld reason", "an app");
        return known != null ? known : HohenheimActivityAction.RestartWithheld.NONE;
    }

    /** @return the {@link #RESTART_WITHHELD} key of one reason */
    public static @NonNull String keyOf(HohenheimActivityAction.@NonNull RestartWithheld withheld) {
        return BlastString.lower(withheld.name());
    }

    /**
     * Adds an ERROR cause's stoppage to a statement that stamps it: the cause, its kept detail, the moment and why no
     * restart followed; a failed start also clears {@link #STARTED_AT}, which no longer names what runs.
     *
     * AIDEV-NOTE: InstanceOperationGuard's fenced ERROR stamps are its writers; a test seeds a stoppage through it too,
     * so a reader is proven against the facts production writes.
     *
     * @param cause  a verb whose {@link HohenheimActivityAction#errorCause()} is a cause, or null for none
     * @param detail the cause's detail (an exit code, a failure's message), kept as {@link #stoppageDetailOf} keeps it
     * @return the statement, unchanged when there is no cause
     */
    public static @NonNull QueryBuilder<Row> withStoppage(@NonNull QueryBuilder<Row> statement,
                                                         @Nullable HohenheimActivityAction cause,
                                                         @Nullable String detail) {
        if (cause == null) {
            return statement;
        }
        QueryBuilder<Row> stamped = statement
            .assign(STOPPAGE_CAUSE, cause.id().getPath())
            .assign(STOPPAGE_DETAIL, stoppageDetailOf(cause, detail))
            .assign(STOPPAGE_AT, Now.instant())
            .assign(RESTART_WITHHELD, keyOf(cause.restartWithheld()));
        return switch (cause.errorPhase()) {
            case START -> stamped.assign(STARTED_AT, null);
            case RUNNING -> stamped;
        };
    }

    /**
     * Adds a status to a statement that stamps it, with what that status does to the stored stoppage: an ERROR cause's
     * stoppage stamped beside it ({@link #withStoppage}), a stoppage a status that ends it leaves behind cleared
     * ({@link InstanceStatus#endsStoppage}), any other kept.
     *
     * AIDEV-NOTE: found on Daystrom 2026-12-05: bb-lobby and bb-velocity ran with the crash loop of 2026-11-28 still
     * stored beside running, since no write that brought them back cleared it. Every fenced status write goes through
     * here (InstanceOperationGuard), a sweep's confirmation of a running app too, so such a row heals at its next
     * sweep. An unknown status keeps the stoppage (fail closed: nothing is forgotten on a guess).
     *
     * @param cause  a verb whose {@link HohenheimActivityAction#errorCause()} is a cause, or null for none
     * @param detail the cause's detail, as {@link #withStoppage} keeps it
     * @return the statement
     */
    public static @NonNull QueryBuilder<Row> withStatus(@NonNull QueryBuilder<Row> statement, @NonNull String status,
                                                       @Nullable HohenheimActivityAction cause,
                                                       @Nullable String detail) {
        QueryBuilder<Row> stamped = statement.assign(STATUS, status);
        if (cause != null) {
            return withStoppage(stamped, cause, detail);
        }
        InstanceStatus member = InstanceStatus.forToken(status);
        if (member == null || !member.endsStoppage()) {
            return stamped;
        }
        return stamped.assign(STOPPAGE_CAUSE, null).assign(STOPPAGE_DETAIL, null).assign(STOPPAGE_AT, null)
            .assign(RESTART_WITHHELD, null);
    }

    /** @return the first line of the detail a cause's fact declares, null where it declares none or it is blank */
    public static @Nullable String stoppageDetailOf(@NonNull HohenheimActivityAction cause, @Nullable String detail) {
        String kept = switch (cause.errorCause()) {
            case EXIT_CODE, MESSAGE -> detail;
            case NONE, PLAIN, HOST_ISOLATION -> null;
        };
        return Texts.blankAsNull(kept == null ? null : firstLine(kept.strip()));
    }

    /** @return the text up to its first line break; String.lines() is missing in the browser build */
    private static @NonNull String firstLine(@NonNull String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                return text.substring(0, i);
            }
        }
        return text;
    }

    /** @return the cause's history fact, its body the first line of the detail the cause declares, else none */
    public static @NonNull Change stoppageFact(@NonNull HohenheimActivityAction cause, @Nullable String detail) {
        String line = stoppageDetailOf(cause, detail);
        String key = cause.causeDetailKey();
        return key == null || line == null ? Change.fact(cause) : Change.fact(cause, Map.of(key, line));
    }

    /** @return whether a verb can be a {@link #STOPPAGE_CAUSE}: every ERROR cause, and the legacy correction */
    private static boolean recordsStoppage(@NonNull HohenheimActivityAction action) {
        return action.errorCause().isCause() || action == HohenheimActivityAction.RECONCILED;
    }

    /**
     * Save a configuration change through the full save pipeline; an existing record's {@link #OPERATION_OWNED}
     * columns are dropped from the row first and stay as stored.
     *
     * @return the saved row
     */
    public static @NonNull Row saveConfiguration(@NonNull Row row) {
        return Models.get(InstanceModel.class).save(prepareConfigurationSave(row));
    }

    /** Removes operation-owned state before another configuration writer enters its normal save pipeline. */
    public static @NonNull Row prepareConfigurationSave(@NonNull Row row) {
        if (row.get(ID) != null) {
            for (Field<?, ?> owned : OPERATION_OWNED) {
                row.remove(owned.getName());
            }
            // A told alert's mark is the sweep's alone: a form loaded before it was set must not clear it.
            for (Field<?, ?> stamp : ALERT_STAMPS) {
                row.remove(stamp.getName());
            }
        }
        return row;
    }

    /**
     * Instances are soft-deleted (destroy trashes the record, the backups and history outlive
     * it): the behaviour adopts {@link #DELETED_AT} and hides trashed rows from every default
     * find, count and updateAll.
     *
     * AIDEV-NOTE: the SiteModel.SOFT_DELETE rules hold here verbatim: a trashed read says so
     * ({@code withTrashed()}, {@code onlyTrashed()}, {@link StoredRows}), a physical removal is
     * {@code forceDelete}, and a {@code Criteria.related} hop into instances spells
     * {@code SOFT_DELETE.isNotTrashed()} because relation subqueries run no find hooks.
     */
    public static final SoftDeleteBehaviour SOFT_DELETE = SCHEMA.addBehaviour(SoftDeleteBehaviour.create());

    /**
     * The host relation, for relational filtering ("host name contains x" in the
     * instance list); {@link #HOST_ID} stays the written column.
     */
    public static final BelongsTo<HostModel> HOST =
        SCHEMA.addRelation(BelongsTo.to(HostModel.class)
            .name("server")
            .localKey(HOST_ID)
            .remoteKey(HostModel.ID)
            .build());

    /** The template this instance was created from; its delete refuses while a live row names it. */
    public static final BelongsTo<InstanceTemplateModel> TEMPLATE =
        SCHEMA.addRelation(BelongsTo.to(InstanceTemplateModel.class)
            .name("template")
            .localKey(TEMPLATE_ID)
            .remoteKey(InstanceTemplateModel.ID)
            .build());

    /** The runtime image this instance runs inside; its delete refuses while a live row names it. */
    public static final BelongsTo<RuntimeImageModel> RUNTIME_IMAGE =
        SCHEMA.addRelation(BelongsTo.to(RuntimeImageModel.class)
            .name("runtime_image")
            .localKey(RUNTIME_IMAGE_ID)
            .remoteKey(RuntimeImageModel.ID)
            .build());

    /**
     * The storage this instance's backups go to, so a change of {@link #BACKUP_TARGET_ID} reads as that storage's
     * code and name, never its id (2026-11-30: "Backup target set to 6").
     */
    public static final BelongsTo<BackupTargetModel> BACKUP_TARGET =
        SCHEMA.addRelation(BelongsTo.to(BackupTargetModel.class)
            .name("backup_target")
            .localKey(BACKUP_TARGET_ID)
            .remoteKey(BackupTargetModel.ID)
            .build());

    /**
     * The stack service this instance is the lowered workload of.
     *
     * AIDEV-NOTE: {@link #GENERATED_FOR_ID} is POLYMORPHIC ({@link #GENERATED_FOR_MODEL}
     * names the owning model), so this relation is only meaningful beside a
     * {@code GENERATED_FOR_MODEL.eq(StackServiceModel.MODEL_ID.toString())} criteria: on its
     * own it would happily match a site's release instance whose owner id collides with a
     * service id. It exists so a service delete can ask, correlated, whether a LIVE workload
     * still hangs off a doomed service (StackCascades).
     */
    public static final BelongsTo<StackServiceModel> OWNING_STACK_SERVICE =
        SCHEMA.addRelation(BelongsTo.to(StackServiceModel.class)
            .name("owning_stack_service")
            .localKey(GENERATED_FOR_ID)
            .remoteKey(StackServiceModel.ID)
            .build());

    static {
        SCHEMA.setDisplayFields(NAME);
        // DELETED_AT is lifecycle state by SOFT_DELETE's own declaration (it used to be a
        // hand-rolled soft delete with an explicit addLifecycleField here), so a revision or
        // snapshot replay never undeletes a destroyed record.
        // Fold any host spelling (row id, name, registry key) onto THE canonical servers.id
        // at write time -- a fifth spelling of "which host" is exactly what C3 removed.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.has(HOST_ID.getName())
                    && row.get(HOST_ID.getName()) != null) {
                row.set(HOST_ID, HostModel.canonicalHostId(row.get(HOST_ID.getName())));
            }
        });
        // A delete carries only CRITERIA (row is null in the hook context), so the doomed
        // owners are captured before the rows disappear and their port claims parked in
        // "releasing" after -- an afterRemove-only hook would silently release NOTHING and
        // the ports would be permanently unclaimable.
        PortLedger.parkClaimsOnRemove(SCHEMA);
        // A record whose app moved to another server of the cluster is never untrashed here: its code lives there.
        SCHEMA.addBeforeValidateHook(context -> StoredRows.refuseRestore(context, Models.get(InstanceModel.class),
            DELETED_AT, InstanceModel::movedAway));
    }

    /** @return the words an app that moved to another server of the cluster ({@link #MOVE_TO}) stays in the trash in */
    private static @Nullable Microcopy movedAway(@NonNull Row app) {
        return app.get(MOVE_TO) == null ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moved_away")
            .withArg("name", String.valueOf((Object) app.get(NAME))).withArg("server", movedToName(app));
    }

    /** @return the name of the server a record moves or moved to, its identity when no name was kept */
    public static @NonNull String movedToName(@NonNull Row row) {
        String name = row.get(MOVE_TO_NAME);
        return name != null ? name : String.valueOf((Object) row.get(MOVE_TO));
    }

    /** @return whether a save of the row writes its forward ({@link #FORWARD_UNTIL}, {@link #FORWARD_TO}) */
    public static boolean writesForward(@Nullable Row row) {
        return row != null && (row.isWritten(FORWARD_UNTIL) || row.isWritten(FORWARD_TO));
    }

    /** Every instance that is not soft-deleted, newest first. */
    public List<Row> findLive() {
        return find()
            .orderBy(CREATED_AT, SortOrder.DESC)
            .all();
    }

    /**
     * THE live AUTHORED instances: not soft-deleted and not generated by a product tier.
     *
     * AIDEV-NOTE: the one spelling the /manage scope (TenantScopes.INSTANCES), the instance
     * API and the instance file API all read. A generated row is managed through its owning
     * record's surface only, so a lane that spelled the pair itself could drift into
     * addressing one.
     */
    public static @NonNull Criteria liveAuthored() {
        // AIDEV-NOTE: the trash half stays spelled (through the behaviour) because this
        // criteria also rides record-source access predicates and relation hops, where no
        // find hook runs; on a plain find it is redundant and harmless.
        return Criteria.and(SOFT_DELETE.isNotTrashed(), authored());
    }

    /** @return the AUTHORED instances in either archived lane: not generated by a product tier */
    public static @NonNull Criteria authored() {
        return GENERATED_BY.isNull();
    }

    /**
     * Clear {@code reference} on every TRASHED instance {@code scope} matches, so the row it
     * names can be deleted while foreign keys are enforced.
     *
     * AIDEV-NOTE: THE detach of a destroyed workload's history pointers, called by a delete
     * hook only AFTER its refusal of live references passed (HostModel for server_id,
     * InstanceCatalogGuards for template_id and runtime_image_id). A trashed row keeps
     * referencing its host, template and image, and since foreign keys are enforced
     * (zenit 8a86d3c2) that turned every host, template and image a destroyed workload ever
     * used into a row nobody can delete: there is no purge lane for trashed instances, and
     * one would drop the backup and snapshot history that outlives them. The pointer is
     * history only -- a restore reads the backup manifest, not the source row -- so it is
     * cleared, never the row. A cleared server_id reads as the local daemon (the column's
     * null convention), which is the same answer the restore lane already gives a backup
     * whose source row is gone. Ids are collected first so the UPDATE carries a plain id
     * list instead of the caller's relation criteria.
     */
    public static void detachTrashed(@NonNull IntegerField reference, @NonNull Criteria scope) {
        InstanceModel model = Models.get(InstanceModel.class);
        List<Integer> trashed = new ArrayList<>();
        for (Row row : model.find().onlyTrashed().where(scope).all()) {
            trashed.add(row.get(ID));
        }
        if (trashed.isEmpty()) {
            return;
        }
        // withTrashed: an updateAll is scoped by the find hooks too, and these rows ARE trashed.
        model.find().withTrashed().where(ID.in(trashed)).assign(reference, null).updateAll();
    }

    /** What a reader calls an instance: an app, never "instance", in every language. */
    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app", "apps", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app", "apps", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Instance"; }

    @Override
    public String getTableName() { return "instances"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** Keyed by the record itself and by the owner of a generated record, so an application hears its releases. */
    @Override
    public @NonNull List<Field<?, ?>> getChangeKeyFields() { return List.of(ID, GENERATED_FOR_ID); }

    /**
     * How long one actor's consecutive same-kind actions on a record read as one entry: an SFTP client's uploads
     * folded for as long as its run lasted, and the idle timeout is what ends a run.
     */
    private static final Duration SESSION_QUIET = Duration.ofMinutes(Objects.requireNonNull(
        HohenheimSettings.Sftp.IDLE_TIMEOUT_MINUTES.getDefaultValue(), "the SFTP idle timeout's default"));

    /** The disk sweeper's readings: what the machine measured, never a change to the app. */
    private static final List<Field<?, ?>> DISK_OBSERVATIONS = List.of(DISK_USED_BYTES, DISK_LIMIT_BYTES,
        DISK_OBSERVED_AT);

    /**
     * The charges the quota and capacity hooks stamp to release exactly what they booked: the system's bookkeeping,
     * never a change anyone made to the app.
     */
    private static final List<Field<?, ?>> RESERVATION_STAMPS = List.of(QUOTA_BUCKET, CAPACITY_MB, QUOTA_MEMORY_MB,
        ROOT_DISK_BUCKET);

    /** The marks of alerts the system told about the app: its own bookkeeping, never a change anyone made. */
    private static final List<Field<?, ?>> ALERT_STAMPS = List.of(BACKUP_OVERDUE_AT);

    /**
     * Values are captured, an app's configuration changes included, and {@link #RECORDED_OPERATION_STATE} with them;
     * a cause or correction is recorded as its own fact.
     *
     * AIDEV-NOTE: the disk readings are excepted. Recorded, the 10-minute sweep wrote "System changed alpvm" into
     * every measured app's history six times an hour (3,900 rows on one VM by 2026-11-14), burying what people did.
     * The reservation stamps are excepted too: recorded, every create read "Quota bucket set to ..." and "Capacity
     * mb set to 32 MB" as if a person had set them. QuotaDimensionDriftTest proves every field a ChargedModel
     * dimension's stamp() writes stays out of its model's history; the migration handoff's fenced re-stamp of
     * CAPACITY_MB (InstanceOperationGuard) writes a field this list already leaves out.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().values()
        // The other operation-owned stamps were never recorded: the old code wrote them only through
        // InstanceOperationGuard's hook-free fenced updateAll.
        .except(Stream.concat(Stream.concat(Stream.concat(DISK_OBSERVATIONS.stream(), RESERVATION_STAMPS.stream()),
                ALERT_STAMPS.stream()),
                OPERATION_OWNED.stream().filter(field -> !RECORDED_OPERATION_STATE.contains(field)))
            .toArray(Field<?, ?>[]::new))
        .foldingSessionsWithin(SESSION_QUIET));
}
