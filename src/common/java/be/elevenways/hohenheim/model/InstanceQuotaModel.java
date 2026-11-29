package be.elevenways.hohenheim.model;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Per-owner quota overrides: one row per packed manage-grant subject set (the
 * DatabaseModel.MEMORY_LIMIT_MB precedent -- real nullable columns, never
 * settings-map keys), each consulted by its reserve hook ahead of the matching
 * {@code hohenheim.quota.*_per_owner} default. SIX dimensions:
 * {@link #MAX_INSTANCES}, {@link #MAX_MEMORY_MB}, {@link #MAX_DISK_GB},
 * {@link #MAX_NICS}, {@link #MAX_SITES} and {@link #MAX_DATABASES}, and one ceiling per app,
 * {@link #MAX_APP_MEMORY_MB}.
 *
 * AIDEV-NOTE: the table is still called {@code instance_quotas} and the model is still
 * called InstanceQuota, and both names are now narrower than the thing: this is THE
 * per-owner quota row for every dimension hohenheim rations -- instances, their memory,
 * their disks and NICs, SITES and managed DATABASES. One row per owner is the point -- an
 * operator sets a tenant's whole budget on one form instead of hunting three tables -- so
 * the alternative was a second override table with the same key and the same semantics,
 * which is worse than a historical name. Do not add a parallel one.
 *
 * AIDEV-NOTE: memory here is the per-OWNER budget, which is a different question from
 * {@code InstanceCapacity}'s per-HOST budget: the host asks "does this machine have the
 * RAM", the owner asks "may this tenant have it at all". Both book the SAME number -- the
 * workload's declared {@code memory_limit_mb}, else its kind's declared footprint -- which
 * is also the cgroup/VM cap the driver applies, so neither ledger is an estimate.
 *
 * @author Jelle De Loecker
 */
public class InstanceQuotaModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_quota");
    /** The instance quota model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceQuotaModel> REF = ModelRef.of(InstanceQuotaModel.class, MODEL_ID);

    static {
        AssistantNoun.declare(MODEL_ID, InstanceQuotaModel.class, "app_quota");
    }

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /**
     * The owner: the packed manage-grant subject set (HohenheimAccess.packSubjects --
     * sorted, newline-joined), "" for the operator. One override per owner, enforced
     * by the unique index the migration declares.
     */
    public static final StringField SUBJECTS = SCHEMA.addField(
        StringField.builder().name("subjects")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("quota_subjects"))
            .help(HohenheimMicrocopy.HELP.of("quota_subjects"))
            .build());

    /** The override cap; 0 refuses every new instance for this owner, null = no override. */
    public static final IntegerField MAX_INSTANCES = SCHEMA.addField(
        IntegerField.builder().name("max_instances")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_instances"))
            .help(HohenheimMicrocopy.HELP.of("max_instances"))
            .build());

    /**
     * Workload-memory cap in MB (sum over the owner's live instances, each charged at the
     * memory its driver actually caps it to); same 0/null semantics.
     */
    public static final IntegerField MAX_MEMORY_MB = SCHEMA.addField(
        IntegerField.builder().name("max_memory_mb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_memory_mb"))
            .help(HohenheimMicrocopy.HELP.of("max_memory_mb"))
            .byteSize(ByteUnit.MEGABYTE)
            .build());

    /** Attached-disk cap in GB (sum over the owner's device rows); same 0/null semantics. */
    public static final IntegerField MAX_DISK_GB = SCHEMA.addField(
        IntegerField.builder().name("max_disk_gb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_disk_gb"))
            .help(HohenheimMicrocopy.HELP.of("max_disk_gb"))
            .byteSize(ByteUnit.GIGABYTE)
            .build());

    /** Extra-NIC cap (count over the owner's device rows); same 0/null semantics. */
    public static final IntegerField MAX_NICS = SCHEMA.addField(
        IntegerField.builder().name("max_nics")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_nics"))
            .help(HohenheimMicrocopy.HELP.of("max_nics"))
            .build());

    /** Live-site cap (count over the owner's non-trashed sites); same 0/null semantics. */
    public static final IntegerField MAX_SITES = SCHEMA.addField(
        IntegerField.builder().name("max_sites")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_sites"))
            .help(HohenheimMicrocopy.HELP.of("max_sites"))
            .build());

    /** Managed-database cap (count over the owner's database records); same 0/null semantics. */
    public static final IntegerField MAX_DATABASES = SCHEMA.addField(
        IntegerField.builder().name("max_databases")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_databases"))
            .help(HohenheimMicrocopy.HELP.of("max_databases"))
            .build());

    /**
     * The memory ONE of the owner's apps may take, in MB (a project's "one server may take up to"): asked of each app
     * as its memory is claimed (InstanceQuota.MEMORY), never summed; 0 refuses every app, null is no ceiling. It has
     * no global default: an owner without a row is not capped per app.
     */
    public static final IntegerField MAX_APP_MEMORY_MB = SCHEMA.addField(
        IntegerField.builder().name("max_app_memory_mb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("max_app_memory_mb"))
            .help(HohenheimMicrocopy.HELP.of("max_app_memory_mb"))
            .byteSize(ByteUnit.MEGABYTE)
            .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(SUBJECTS);
        // A negative cap has no meaning; refusing it here keeps "0 = nothing allowed"
        // unambiguous instead of another silent non-positive-means-unlimited lane.
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            for (IntegerField cap : new IntegerField[] {MAX_INSTANCES, MAX_MEMORY_MB, MAX_DISK_GB,
                    MAX_NICS, MAX_SITES, MAX_DATABASES, MAX_APP_MEMORY_MB}) {
                if (!row.has(cap.getName())) {
                    continue;
                }
                Object value = row.get(cap.getName());
                if (value instanceof Integer max && max < 0) {
                    throw Violations.ofField(cap.getName(), max,
                        HohenheimMicrocopy.VIOLATIONS.of("quota_negative"));
                }
            }
        });
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app quota", "app quotas", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-quotum", "app-quota", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "InstanceQuota"; }
    @Override public String getTableName() { return "instance_quotas"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /** Plumbing: recorded, kept out of people's feeds. */
    public static final HistoryBehaviour HISTORY =
        SCHEMA.addBehaviour(HistoryBehaviour.optional().changes().internal());
}
