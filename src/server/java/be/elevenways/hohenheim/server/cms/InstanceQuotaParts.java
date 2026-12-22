package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceChildDeletes;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.PatchBase;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.QuickCreateSpec;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.RowSave;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.Array;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.AccountRows;
import be.elevenways.zenit.auth.server.SubjectLookup;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.validation.validator.Required;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;

/**
 * Per-owner quota overrides from parts: the floor IS the page (list, forms, writes), because an override offers nothing
 * beyond its cap columns. The owner is PICKED, one or more accounts and permission groups (several are an owner they
 * share), never typed: an owner token names a UUID nobody can be asked to type.
 *
 * AIDEV-NOTE: the form edits the owner as its subjects ({@link #OWNERS}) while the column stores their pack. The pack
 * is written by {@link HohenheimAccess#packSubjects} alone, the one home every bucket stamp and owner lookup packs
 * through, so an override names exactly the bucket its owner is charged in.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceQuotaParts {

    /** One owner subject ({@code user:<uuid>}, {@code group:<uuid>}), as the owner picker offers it. */
    private static final StringField OWNER = StringField.builder().name("subject").build();

    /**
     * The owner as the form edits it: the subjects {@link InstanceQuotaModel#SUBJECTS} packs, under the column's name,
     * so the row read hands the reads the packed text to unpack ({@link #ownerValues}) and the save hands the picked
     * subjects to {@link #packOwners}.
     */
    private static final ListField<String> OWNERS = ListField.<String>builder(OWNER)
        .name(InstanceQuotaModel.SUBJECTS.getName())
        .label(InstanceQuotaModel.SUBJECTS.getAttribute(FieldAttributes.LABEL_MICROCOPY))
        .help(InstanceQuotaModel.SUBJECTS.getAttribute(FieldAttributes.HELP))
        .build();

    /** The argument naming the people and roles that share one set of limits, by their codes. */
    public static final String OWNERS_ARGUMENT = "owners";

    /** The argument taking an owner's limits away. */
    private static final String REMOVE = "remove";

    /** Each cap a tool sets, by the name it gives it: an app is never called an instance. */
    static final Map<String, Field<?, ?>> CAPS = Map.of("max_apps", InstanceQuotaModel.MAX_INSTANCES,
        InstanceQuotaModel.MAX_MEMORY_MB.getInputName(), InstanceQuotaModel.MAX_MEMORY_MB,
        InstanceQuotaModel.MAX_DISK_GB.getInputName(), InstanceQuotaModel.MAX_DISK_GB,
        InstanceQuotaModel.MAX_NICS.getInputName(), InstanceQuotaModel.MAX_NICS,
        InstanceQuotaModel.MAX_SITES.getInputName(), InstanceQuotaModel.MAX_SITES,
        InstanceQuotaModel.MAX_DATABASES.getInputName(), InstanceQuotaModel.MAX_DATABASES,
        InstanceQuotaModel.MAX_APP_MEMORY_MB.getInputName(), InstanceQuotaModel.MAX_APP_MEMORY_MB);

    /**
     * Sets one owner's limits, the owner named by its people's and roles' codes in any order: the same owner again
     * changes them, {@code remove} takes them away, each through the operator's quota page as its form and delete do.
     * A patch, so a limit sent as null clears it and one left out stays as it is.
     */
    public static final Operation<Void, OperationInput.Values, String> SET =
            Operation.declare(HohenheimIds.id("set_quota"))
        .happened(OperationSentences.of("set_quota"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("set_quota"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("set_quota_description"))
        .noSubject()
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.derived(setForm()))
        .result(String.class)
        .patchable()
        .facts(OperationFact.IDEMPOTENT)
        .command(OperationCommand.perVerb().onDatasource("default"))
        .register();

    static {
        // No stored record is the base (the owners name the row), so a change writes what the call sent.
        OperationHandlers.attach(SET)
            .patchBase(PatchBase.ofValues(SET, (none, access) -> Map.of()))
            .handle(call -> set(Objects.requireNonNull(call.input()), call.patched(),
                Objects.requireNonNull(call.access(), "a quota is set by its caller")));
    }

    private InstanceQuotaParts() {
    }

    /** @return the operator's quota overrides */
    public static @NonNull PanelResource<Row> admin() {
        // AIDEV-NOTE: every override column the reserve hooks read must be ON this form. M073 added max_disk_gb and
        // max_nics and OwnerBudget.DISK_GB/NICS.limitFor consult them, but they were once absent here:
        // the columns existed, were enforced, carried form copy, and could not be set by anyone. Adding a cap
        // column without adding it here is the silent-success shape.
        FormSpec form = FormSpec.builder()
            .add(Array.of(OWNERS, OWNER).options(OptionSource.dynamic(InstanceQuotaParts::ownerOptions)).build())
            .add(InstanceQuotaModel.MAX_INSTANCES)
            .add(InstanceQuotaModel.MAX_MEMORY_MB)
            .add(InstanceQuotaModel.MAX_DISK_GB)
            .add(InstanceQuotaModel.MAX_NICS)
            .add(InstanceQuotaModel.MAX_SITES)
            .add(InstanceQuotaModel.MAX_DATABASES)
            .add(InstanceQuotaModel.MAX_APP_MEMORY_MB)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(InstanceQuotaModel.SUBJECTS).filterable().copyable().build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_INSTANCES).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_MEMORY_MB).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_DISK_GB).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_NICS).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_SITES).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_DATABASES).build())
            .column(ColumnSpec.fromField(InstanceQuotaModel.MAX_APP_MEMORY_MB).build())
            .build();
        return PanelResource.builder(HohenheimIds.id("instance_quota"), HohenheimSlugs.INSTANCE_QUOTAS,
                SubjectType.record(InstanceQuotaModel.REF))
            .label(HohenheimMicrocopy.INSTANCE_QUOTA.of("plural"))
            .recordLabel(HohenheimMicrocopy.INSTANCE_QUOTA.of("singular"))
            // Demoted out of the sidebar, so this sentence reaches a reader through the panel index and the
            // related-pages menu of the list that names it.
            .description(CmsSupport.navHint(HohenheimMicrocopy.INSTANCE_QUOTA))
            .icon(Icon.of("gauge"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(16)
            .showInNav(false)
            .standsUnder(HohenheimSlugs.INSTANCES)
            .reads(ResourceReads.rows().mapValues(InstanceQuotaParts::ownerValues)
                .mapCells((row, column) -> InstanceQuotaModel.SUBJECTS.getName().equals(column.name())
                    ? HohenheimAccess.labelSubjects(row.get(InstanceQuotaModel.SUBJECTS)) : null)
                .title(quota -> Microcopy.literalOrNull(title(quota))))
            .form(ResourceForm.<Row>of(form)
                // The owner and the two caps an override is usually opened for; the rest default to unlimited. The
                // owner is the same multi-select the full form draws, so a shared owner is added here too.
                .quickCreate(QuickCreateSpec.of(InstanceQuotaModel.SUBJECTS.getName(),
                    InstanceQuotaModel.MAX_INSTANCES.getName(), InstanceQuotaModel.MAX_MEMORY_MB.getName()))
                // AIDEV-NOTE: every cap, and only the caps. A cap is read at RESERVE time (InstanceQuota) and never
                // swept retroactively, so lowering one here cannot retire anything already running: it decides the
                // next reservation, which is what an operator raising a limit mid-incident wants. SUBJECTS is excluded
                // because it is the row's unique key: retyping it in place silently re-points the override at another
                // owner, which reads as "I edited a number".
                .inlineEditable(InstanceQuotaModel.MAX_INSTANCES, InstanceQuotaModel.MAX_MEMORY_MB,
                    InstanceQuotaModel.MAX_DISK_GB, InstanceQuotaModel.MAX_NICS, InstanceQuotaModel.MAX_SITES,
                    InstanceQuotaModel.MAX_DATABASES, InstanceQuotaModel.MAX_APP_MEMORY_MB)
                .build())
            // The subject expression is the only text a quota carries.
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(InstanceQuotaModel.SUBJECTS).build())
            .writes(ResourceMutations.rows().create().update().delete(InstanceChildDeletes.QUOTA)
                .beforeSave(InstanceQuotaParts::packOwners).build())
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    /**
     * Every subject an owner can be made of, each once: every account, every permission group, and every subject the
     * stored owner names that neither answers any more (deleted since), offered as itself so saving a cap never drops
     * it from the owner.
     */
    private static @NonNull List<FieldOption<String>> ownerOptions(@Nullable EditContext context) {
        Map<String, String> owners = new LinkedHashMap<>();
        for (Row user : Models.get(UserModel.class).find().where(AccountRows.personCriteria())
                .orderBy(UserModel.ID, SortOrder.ASC).all()) {
            String subject = new SubjectTag(GrantSubjectType.USER, user.get(UserModel.ID)).token();
            owners.putIfAbsent(subject, HohenheimAccess.labelSubjects(subject));
        }
        // The reader names a declared role; the label shown is the subject's own all the same (labelSubjects).
        AccessContext reader = context != null ? context.accessContext() : AccessContext.anonymous();
        for (Row group : Models.get(PermissionGroupModel.class).find()
                .orderBy(PermissionGroupModel.ID, SortOrder.ASC).all()) {
            DataItem item = SubjectLookup.groupItem(group, reader);
            if (item != null) {
                owners.putIfAbsent(item.value(), HohenheimAccess.labelSubjects(item.value()));
            }
        }
        if (context != null && context.record() instanceof Row quota) {
            for (String subject : storedSubjects(quota)) {
                owners.putIfAbsent(subject, HohenheimAccess.labelSubjects(subject));
            }
        }
        List<FieldOption<String>> options = new ArrayList<>(owners.size());
        owners.forEach((subject, label) -> options.add(FieldOption.of(subject, Microcopy.literal(label))));
        return options;
    }

    /** @return the record's form values, its owner as the subjects its stored pack names */
    private static @NonNull Map<String, Object> ownerValues(@NonNull Row quota, @NonNull Map<String, Object> values) {
        Map<String, Object> mapped = new LinkedHashMap<>(values);
        mapped.put(OWNERS.getName(), new ArrayList<>(storedSubjects(quota)));
        return mapped;
    }

    /** @return the subjects the row's stored pack names; none while the row holds no pack (a picked list unsaved) */
    private static @NonNull Set<String> storedSubjects(@NonNull Row quota) {
        return quota.get(InstanceQuotaModel.SUBJECTS.getName()) instanceof String pack
            ? HohenheimAccess.parseSubjects(pack) : Set.of();
    }

    /** Stores the picked subjects as the owner's pack; none picked is the operator's empty pack. */
    private static void packOwners(@NonNull RowSave save) {
        // Only if sent: a write that leaves the owners alone carries no key for them.
        String owners = OWNERS.getName();
        if (save.values().containsKey(owners) && save.values().get(owners) instanceof List<?> picked) {
            LinkedHashSet<String> subjects = new LinkedHashSet<>();
            for (Object subject : picked) {
                subjects.add(String.valueOf(subject));
            }
            save.row().set(InstanceQuotaModel.SUBJECTS, HohenheimAccess.packSubjects(subjects));
        }
    }

    /**
     * The owners' names wherever a quota is SPOKEN ABOUT rather than listed, so a delete confirmation never asks an
     * operator to retire "user:0190f3a2-...".
     *
     * AIDEV-NOTE: the label is {@link HohenheimAccess#labelSubjects}' and never a lookup spelled here: the released
     * claim list renders the same packed set, and two labellers is how one of them ends up printing a raw token. The
     * empty (operator) set labels to nothing, so that one case keeps the derived title.
     */
    static @Nullable String title(@NonNull Row quota) {
        String labels = HohenheimAccess.labelSubjects(quota.get(InstanceQuotaModel.SUBJECTS));
        return labels.isEmpty() ? null : labels;
    }

    /** @return the set's form: the owner's codes, every cap under its tool name, and the removal */
    private static @NonNull FormSpec setForm() {
        StringField code = StringField.builder("text").build();
        FormSpec.Builder form = FormSpec.builder().add(Array.of(ListField.builder(code).name(OWNERS_ARGUMENT)
            .help(HohenheimMicrocopy.HELP.of("quota_owners"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.of(UserModel.MODEL_ID,
                PermissionGroupModel.MODEL_ID)).build(), code).build());
        CAPS.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .forEach(cap -> form.add(Plain.of(cap.getValue()).named(cap.getKey())));
        return form.add(Plain.of(BooleanField.builder(REMOVE).defaultValue(false)
            .help(HohenheimMicrocopy.HELP.of("quota_remove")).build())).build();
    }

    /**
     * Creates, changes or removes the limits of the owner the call names, through the operator's quota page.
     *
     * @param sent the entries the call named, null for a full input, which names what it coerced
     * @return what was done, with the owner's names
     */
    private static @NonNull String set(OperationInput.@NonNull Values input, @Nullable Set<String> sent,
                                       @NonNull AccessContext caller) {
        Set<String> given = sent != null ? sent : input.coerced().keySet();
        // An empty list is the administrators' own limits; a call that names no owners names nobody, so it sets none.
        if (!given.contains(OWNERS_ARGUMENT) || !(input.get(OWNERS_ARGUMENT) instanceof List<?> owners)) {
            throw Violations.ofField(OWNERS_ARGUMENT, null,
                Required.DEFAULT_MESSAGE_KEY.copy().withArg("field", OWNERS_ARGUMENT));
        }
        Set<String> subjects = new LinkedHashSet<>();
        for (Object owner : owners) subjects.add(subjectOf(String.valueOf(owner)));
        Map<String, Object> caps = new LinkedHashMap<>();
        for (String cap : CAPS.keySet()) {
            if (given.contains(cap)) {
                caps.put(cap, input.get(cap));
            }
        }
        return setLimits(subjects, caps, Boolean.TRUE.equals(input.get(REMOVE)), caller);
    }

    /**
     * Creates, changes or removes one owner's limits through the operator's quota page: THE writer of a limits row,
     * for the set tool and for a project's "What it may use".
     *
     * @param subjects the owner's subjects; empty for the administrators' own limits
     * @param caps     the limits to write by their tool names ({@code max_apps}, {@code max_memory_mb}, ...), a null
     *                 clearing one; a limit left out stays as it is
     * @return what was done, with the owner's names
     */
    static @NonNull String setLimits(@NonNull Set<String> subjects, @NonNull Map<String, Object> caps,
                                     boolean remove, @NonNull AccessContext caller) {
        String pack = HohenheimAccess.packSubjects(subjects);
        String named = subjects.isEmpty() ? "the administrators" : HohenheimAccess.labelSubjects(pack);
        Panel panel = ApiConduits.adminPanel();
        PanelResource<Row> resource = Objects.requireNonNull(CmsSupport.declaredRowEntry(panel,
            HohenheimSlugs.INSTANCE_QUOTAS), "the operator's panel declares the quota page");
        Row found = Models.get(InstanceQuotaModel.class).find().where(InstanceQuotaModel.SUBJECTS.eq(pack)).first();
        if (remove) {
            if (found == null) return "no limits of " + named + ": nothing removed";
            ResourceWrites.delete(panel, resource, found, caller);
            return "limits of " + named + " removed";
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        for (Map.Entry<String, Field<?, ?>> cap : CAPS.entrySet()) {
            if (caps.containsKey(cap.getKey())) {
                raw.put(cap.getValue().getName(), caps.get(cap.getKey()));
            }
        }
        Map<String, String> renamed = new LinkedHashMap<>();
        CAPS.forEach((argument, field) -> renamed.put(field.getName(), argument));
        if (found == null) {
            raw.put(OWNERS.getName(), new ArrayList<>(subjects));
            KindSettingsWrites.speaking(() -> ResourceWrites.create(panel, resource,
                ApiConduits.formValues(resource, raw), caller), renamed);
            return "limits of " + named + " set";
        }
        KindSettingsWrites.speaking(() -> {
            ResourceWrites.update(panel, resource, Objects.requireNonNull(found.get(InstanceQuotaModel.ID)), found,
                ApiConduits.formValues(resource, raw), caller);
            return null;
        }, renamed);
        return KindSettingsWrites.changedLine("limits of " + named, String.join(", ", raw.keySet().stream()
            .map(renamed::get).toList()));
    }

    /**
     * Reads the owner subject a person's or a role's full id stands for.
     *
     * @return the subject token
     * @throws DomainRefusal for an id of neither, which the pipeline's own read of the codes already refused
     */
    private static @NonNull String subjectOf(@NonNull String id) {
        UUID key = UUID.fromString(id);
        if (Models.get(UserModel.class).findById(key) != null) {
            return new SubjectTag(GrantSubjectType.USER, key).token();
        }
        if (Models.get(PermissionGroupModel.class).findById(key) != null) {
            return new SubjectTag(GrantSubjectType.GROUP, key).token();
        }
        throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no person or role " + id);
    }
}
