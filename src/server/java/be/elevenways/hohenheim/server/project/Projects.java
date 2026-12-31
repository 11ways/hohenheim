package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.GrantSubjects;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.auth.model.ApiKeyPrincipal;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.GroupDoorPrincipal;
import be.elevenways.zenit.auth.model.GroupMembershipToken;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.PermissionResolver;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.routing.RouteLocales;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.peer.HeldRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The project tier's one policy home. A project's OWNER identity is its zenit-auth
 * permission group: a record is project-owned when its {@code manage} grant is held
 * by the subject {@code group:<group_id>} and by nothing else, membership is a
 * positive {@code group.<slug>} grant (the framework's one membership walk), and
 * every existing derivation -- sameOwner, quota buckets, placement, the released-claim
 * quarantine -- keeps answering from HohenheimAccess.manageSubjectsOf unchanged.
 *
 * AIDEV-NOTE: "which project owns record X" is DERIVED (subject-set equality), never
 * a column. A record whose subject set carries the project group PLUS extra subjects
 * is deliberately NOT project-owned: partial overlap is a different owner, exactly as
 * sameOwner treats it.
 */
public final class Projects {

    /** Every project group slug starts with this; the rest derives from the name. */
    public static final String GROUP_SLUG_PREFIX = "project-";

    private Projects() {
    }

    // -- identity -------------------------------------------------------------

    /** The owner subject token of a project ({@code group:<id>}). */
    public static @NonNull String subjectOf(@NonNull Row project) {
        UUID groupId = project.get(ProjectModel.GROUP_ID);
        if (groupId == null) {
            throw new IllegalStateException("Project " + project.get(ProjectModel.ID)
                + " carries no owner group; the ProjectGuards write hook did not run");
        }
        return new SubjectTag(GrantSubjectType.GROUP, groupId).token();
    }

    /** The owner subject SET a record owned by this project answers with. */
    public static @NonNull Set<String> ownerSubjectsOf(@NonNull Row project) {
        return Set.of(subjectOf(project));
    }

    /**
     * The project whose owner subject set this is: exactly one {@code group:<id>}
     * token naming a project's group. Any other shape -- empty, per-user, mixed --
     * is not a project owner.
     */
    public static @Nullable Row projectForSubjects(@Nullable Set<String> subjects) {
        UUID group = groupOf(subjects);
        return group == null ? null : projectForGroup(group);
    }

    /** @return the group a subject set of the one project shape names, null for any other shape */
    private static @Nullable UUID groupOf(@Nullable Set<String> subjects) {
        if (subjects == null || subjects.size() != 1) {
            return null;
        }
        SubjectTag subject = SubjectTag.parse(subjects.iterator().next());
        return subject == null || subject.type() != GrantSubjectType.GROUP ? null : subject.id();
    }

    /** The project owning a record, derived from its manage-grant subject set. */
    public static @Nullable Row projectOf(@NonNull Identifier model, @NonNull Object recordId) {
        return projectForSubjects(HohenheimAccess.manageSubjectsOf(model, recordId));
    }

    /**
     * {@link #projectOf} of many records: one read of their manage grants and one of the projects, whatever their
     * number.
     *
     * @return per record key text, the project owning it; a record no project owns is absent, and so is every one
     *         while their grants cannot be read
     */
    public static @NonNull Map<String, Row> projectsOf(@NonNull Identifier model,
                                                       @NonNull Collection<?> recordIds) {
        Map<String, Set<String>> subjects = recordIds.isEmpty() ? Map.of()
            : HohenheimAccess.manageSubjectsOfAll(model, recordIds);
        Map<String, UUID> groups = new LinkedHashMap<>();
        if (subjects != null) {
            subjects.forEach((key, owner) -> {
                UUID group = groupOf(owner);
                if (group != null) groups.put(key, group);
            });
        }
        Map<UUID, Row> byGroup = byGroup(groups.values());
        Map<String, Row> projects = new LinkedHashMap<>();
        groups.forEach((key, group) -> {
            Row project = byGroup.get(group);
            if (project != null) projects.put(key, project);
        });
        return projects;
    }

    /** @return the projects whose owner groups these are, by group, in one read; a group of no project is absent */
    public static @NonNull Map<UUID, Row> byGroup(@NonNull Collection<UUID> groups) {
        Map<UUID, Row> projects = new HashMap<>();
        KeyedRows.byAsked(Models.get(ProjectModel.class).find(), ProjectModel.GROUP_ID, groups)
            .forEach((group, rows) -> projects.put(group, rows.get(0)));
        return projects;
    }

    /**
     * The forward reading of {@link #projectOf}: the ids of a model's records a group's held allow grants manage, each
     * a record (a grant on a whole model names none).
     *
     * @param heldGrants a group's live allowing record grants (RecordGrants.liveAllowsHeldBy), null for none
     * @return the ids of this server's own records among them; a linked server's stand in {@link #managedHeld}
     */
    public static @NonNull List<Object> managedIds(@Nullable List<Row> heldGrants, @NonNull Identifier model) {
        List<Object> ids = new ArrayList<>();
        for (Row grant : heldGrants == null ? List.<Row>of() : heldGrants) {
            Object record = grant.get(RecordGrantModel.RECORD_ID);
            if (record != null && !HeldRow.isSubjectKey(record)
                    && model.toString().equals(grant.get(RecordGrantModel.MODEL))
                    && HohenheimCapabilities.MANAGE.equals(grant.get(RecordGrantModel.CAPABILITY))) {
                ids.add(record);
            }
        }
        return ids;
    }

    /**
     * @return per model, the records of linked servers a group owns, by the id its grants name them by; not one that
     *         left its server and is waited for
     */
    public static @NonNull Map<Identifier, List<String>> managedHeld(@Nullable List<Row> heldGrants) {
        Map<Identifier, List<String>> held = new LinkedHashMap<>();
        for (Row grant : heldGrants == null ? List.<Row>of() : heldGrants) {
            String key = grant.get(RecordGrantModel.RECORD_ID);
            Identifier model = !HeldRow.isSubjectKey(key) || HeldRow.waitingCodeOf(key) != null ? null
                : Identifier.tryParse(grant.get(RecordGrantModel.MODEL));
            if (model != null && HohenheimCapabilities.MANAGE.equals(grant.get(RecordGrantModel.CAPABILITY))) {
                held.computeIfAbsent(model, any -> new ArrayList<>()).add(key);
            }
        }
        return held;
    }

    // -- membership -----------------------------------------------------------

    /** The membership permission of a project's group ({@code group.<slug>}). */
    public static @NonNull String membershipPermissionOf(@NonNull Row project) {
        return membershipPermissionsOf(List.of(project)).getFirst();
    }

    /**
     * {@link #membershipPermissionOf} of each project, in order: one read of their groups per key chunk.
     *
     * @throws IllegalStateException when a project's group is missing or slugless
     */
    public static @NonNull List<String> membershipPermissionsOf(@NonNull List<Row> projects) {
        Set<UUID> groupIds = new LinkedHashSet<>();
        for (Row project : projects) {
            UUID groupId = project.get(ProjectModel.GROUP_ID);
            if (groupId != null) groupIds.add(groupId);
        }
        Map<UUID, Row> groups = new HashMap<>();
        for (List<UUID> chunk : BlastCollection.batches(new ArrayList<>(groupIds), OrmConstants.KEY_CHUNK)) {
            for (Row group : Models.get(PermissionGroupModel.class).find()
                    .where(PermissionGroupModel.ID.in(chunk)).all()) {
                groups.put(group.get(PermissionGroupModel.ID), group);
            }
        }
        List<String> permissions = new ArrayList<>(projects.size());
        for (Row project : projects) {
            UUID groupId = project.get(ProjectModel.GROUP_ID);
            Row group = groupId == null ? null : groups.get(groupId);
            String slug = group == null ? null : group.get(PermissionGroupModel.SLUG);
            if (slug == null) {
                throw new IllegalStateException("Project " + project.get(ProjectModel.ID)
                    + (group == null ? " references a missing permission group "
                            : " references a slugless permission group ")
                    + groupId);
            }
            permissions.add(GroupMembershipToken.of(slug));
        }
        return permissions;
    }

    /**
     * Whether the context may create records INTO this project: an admin always, otherwise a person whose role in the
     * project may create ({@link ProjectPeople#roleOf}), or a whole member of before roles (as he always could).
     *
     * AIDEV-NOTE: the role is read through the principal's grant holding (PermissionResolver.holding), never the
     * account's own walk: at a project's door an account is only that project's member, so it may never create into
     * another project it belongs to elsewhere. The project's allowed templates, servers and limits are the next
     * slice's hook here.
     */
    public static boolean mayCreateInto(@Nullable AccessContext ctx, @NonNull Row project) {
        if (ctx == null) {
            return false;
        }
        if (HohenheimAccess.isAdmin(ctx)) {
            return true;
        }
        UUID group = project.get(ProjectModel.GROUP_ID);
        if (group == null) {
            return false;
        }
        ProjectRoles.Role role = ProjectPeople.roleOf(ctx, group);
        return role != null ? role.mayCreate() : ProjectPeople.holdsWhole(ctx, group);
    }

    /**
     * Whether the context may create an instance at all: the global create permission, or a role that may create in
     * the project the submit names (or the chosen environment's); a whole member of before roles still needs the
     * global permission, as he always did.
     */
    public static boolean mayCreate(@NonNull AccessContext ctx, @Nullable Integer projectId,
                                    @Nullable Integer environmentId) {
        if (HohenheimAccess.canCreateInstances(ctx)) {
            return true;
        }
        Row project = projectId == null && environmentId == null ? null : projectFor(projectId, environmentId);
        ProjectRoles.Role role = project == null ? null : ProjectPeople.roleOf(ctx, project);
        return role != null && role.mayCreate();
    }

    /**
     * @return the project whose address the context stands at, null away from one: what is created there is created
     *         into it
     */
    public static @Nullable Integer doorProjectId(@Nullable AccessContext ctx) {
        if (ctx == null || !(ctx.principal() instanceof GroupDoorPrincipal door)) {
            return null;
        }
        Row project = projectForGroup(door.groupId());
        return project == null ? null : project.get(ProjectModel.ID);
    }

    /**
     * @return whether the context, at a project's address, may create into that project from something it allows:
     *         its "New server"; a project allowing nothing offers it to nobody it binds
     */
    public static boolean mayCreateAtDoor(@NonNull AccessContext ctx) {
        Integer project = doorProjectId(ctx);
        Set<Integer> allowed = project == null ? null : ProjectAllowances.templatesAtDoor(ctx);
        return project != null && mayCreate(ctx, project, null) && (allowed == null || !allowed.isEmpty());
    }

    /**
     * THE create INTO a project: the submitted project (or the chosen environment's) becomes the creation OWNER for
     * {@code create}, so the quota charge, the placement decision, the environment-grouping guard and the planted
     * manage grant all follow the one pinned derivation ({@link HohenheimAccess#withCreationOwner}); membership
     * ({@link #mayCreateInto}) and what the project may use ({@link ProjectAllowances}) are the gate. At a project's
     * address naming neither means that address's project ({@link #intoDoor}); elsewhere, with neither named,
     * {@code create} runs as the caller's own create.
     *
     * AIDEV-NOTE: ONE refusal for an unknown project, an unknown environment, an environment of another project and a
     * project the actor is not a member of, on the field the submit itself named and carrying only the value it
     * submitted. Distinct keys (or a refusal carrying the environment's real project id) were an existence oracle: a
     * tenant could enumerate the installation's project and environment ids by probing.
     *
     * @param template         the template the create makes the record from, null for a create from none (which a
     *                         create bound by the project's allowance is refused)
     * @param projectField     the field a refusal lands on when the submit named a project
     * @param environmentField the field a refusal lands on when it named only an environment
     * @throws Violations {@code project_member_required} when the actor may not create into what the submit named,
     *                    {@code template_not_allowed} when the project does not let him use the template
     */
    public static <T> T createInto(@Nullable Integer projectId, @Nullable Integer environmentId,
                                   @Nullable AccessContext ctx, @Nullable Row template, @NonNull String projectField,
                                   @NonNull String environmentField, @NonNull Supplier<T> create) {
        return createIntoJudged(projectId, environmentId, ctx,
            project -> ProjectAllowances.requireTemplate(ctx, project, template), projectField, environmentField,
            create);
    }

    /**
     * {@link #createInto(Integer, Integer, AccessContext, Row, String, String, Supplier)} of a thing what the project
     * may use judges by its own rule: a database's.
     *
     * @param allowed refuses the create into the project it is handed when the project does not let it be made
     */
    public static <T> T createIntoJudged(@Nullable Integer projectId, @Nullable Integer environmentId,
                                         @Nullable AccessContext ctx, @NonNull Consumer<Row> allowed,
                                         @NonNull String projectField, @NonNull String environmentField,
                                         @NonNull Supplier<T> create) {
        projectId = intoDoor(projectId, environmentId, ctx);
        if (projectId == null && environmentId == null) {
            return create.get();
        }
        Row project = projectFor(projectId, environmentId);
        if (project == null || !mayCreateInto(ctx, project)) {
            throw projectId != null
                ? Violations.ofField(projectField, projectId, HohenheimMicrocopy.VIOLATIONS.of("project_member_required"))
                : Violations.ofField(environmentField, environmentId,
                    HohenheimMicrocopy.VIOLATIONS.of("project_member_required"));
        }
        allowed.accept(project);
        List<T> created = new ArrayList<>(1);
        HohenheimAccess.withCreationOwner(ownerSubjectsOf(project), () -> created.add(create.get()));
        return created.getFirst();
    }

    /**
     * @return the project a create names, and at a project's address with neither a project nor an environment named
     *         that address's project: what is made there is made into it, on every surface (a tool, a forged post)
     */
    public static @Nullable Integer intoDoor(@Nullable Integer projectId, @Nullable Integer environmentId,
                                             @Nullable AccessContext ctx) {
        return projectId == null && environmentId == null ? doorProjectId(ctx) : projectId;
    }

    /**
     * The project a submit creates into: {@code projectId}, or the environment's parent, and null when either names
     * nothing or the two disagree.
     */
    private static @Nullable Row projectFor(@Nullable Integer projectId, @Nullable Integer environmentId) {
        Integer owning = projectId;
        if (environmentId != null) {
            Row environment = Models.get(EnvironmentModel.class).findById(environmentId);
            if (environment == null) {
                return null;
            }
            Integer environmentProject = environment.get(EnvironmentModel.PROJECT_ID);
            if (owning != null && !owning.equals(environmentProject)) {
                return null;
            }
            owning = environmentProject;
        }
        return owning == null ? null : Models.get(ProjectModel.class).findById(owning);
    }

    /**
     * Add a user as a whole project member, the spelling of before roles: he holds the project's whole authority (manage
     * on what it holds) and no role. What the project adoption writes for the owners it moves into a project.
     */
    public static void addMember(@NonNull Row project, @NonNull UUID userId) {
        GrantService.createDirectGrant(GrantSubjectType.USER, userId, membershipPermissionOf(project), true);
    }

    /** Add a whole permission group as a whole member (groups nest through the same walk). */
    public static void addMemberGroup(@NonNull Row project, @NonNull UUID groupId) {
        GrantService.createDirectGrant(GrantSubjectType.GROUP, groupId, membershipPermissionOf(project), true);
    }

    /**
     * THE project-visibility policy every listing surface routes through: an admin sees
     * every project, everyone else the projects they are a MEMBER of -- but a
     * scope-narrowed API key sees none unless its scopes cover the vocabulary
     * project-owned records answer to.
     *
     * AIDEV-NOTE: membership is grant-derived, NOT a record capability, so the capability
     * walk -- the one place zenit-auth applies a key's scope narrowing -- never runs for a
     * membership listing. Without coversOwnedVocabulary below, a key narrowed to an
     * unrelated scope still enumerates its owner's projects: authority it was never
     * granted. This lived as three separate derivations (the PaaS API, the from-template
     * pick, and every future surface); two of them were unguarded. It is ONE derivation
     * now precisely so the next surface cannot forget.
     */
    public static @NonNull List<Row> visibleTo(@NonNull AccessContext ctx) {
        if (HohenheimAccess.isAdmin(ctx)) {
            return Models.get(ProjectModel.class).find()
                .orderBy(ProjectModel.ID, SortOrder.ASC).all();
        }
        if (!coversOwnedVocabulary(ctx)) {
            return List.of();
        }
        return projectsOf(PermissionResolver.holding(ctx.principal()));
    }

    /** @return the projects as choices in their order, each keyed by {@code key} of its id and said by its name */
    public static <K> @NonNull List<FieldOption<K>> optionsOf(@NonNull List<? extends Row> projects,
                                                             @NonNull Function<Integer, K> key) {
        List<FieldOption<K>> options = new ArrayList<>();
        for (Row project : projects) {
            options.add(FieldOption.of(key.apply(project.get(ProjectModel.ID)),
                Microcopy.literal(String.valueOf((Object) project.get(ProjectModel.NAME)))));
        }
        return options;
    }

    /**
     * The criteria face of {@link #visibleTo}, for query-scoped surfaces.
     *
     * @return null for admins (no extra constraint), else a criteria over exactly the
     *         ids {@link #visibleTo} enumerates -- never a second derivation
     */
    public static @Nullable Criteria visibleScope(@NonNull AccessContext ctx) {
        if (HohenheimAccess.isAdmin(ctx)) {
            return null;
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row project : visibleTo(ctx)) {
            Integer id = project.get(ProjectModel.ID);
            if (id != null) {
                ids.add(id);
            }
        }
        // NEVER ID.in(empty), which some backends reject or widen.
        return ids.isEmpty() ? Models.get(ProjectModel.class).matchNone() : ProjectModel.ID.in(ids);
    }

    /**
     * Whether the principal's credential covers the vocabulary every project-owned record
     * answers to. Only API keys carry scopes; a session principal is unnarrowed.
     */
    private static boolean coversOwnedVocabulary(@NonNull AccessContext ctx) {
        if (!(ctx.principal() instanceof ApiKeyPrincipal key)) {
            return true;
        }
        return key.coversCapability(SiteModel.MODEL_ID, HohenheimCapabilities.MANAGE)
            || key.coversCapability(InstanceModel.MODEL_ID, HohenheimCapabilities.MANAGE);
    }

    /**
     * Every project among the holding's groups: one it holds whole (direct or through nested groups) and one it
     * joined through rights that carry something.
     *
     * AIDEV-NOTE: private ON PURPOSE. This is the raw membership walk, with no
     * credential narrowing on it; the only supported entry point for a listing surface
     * is {@link #visibleTo}. Widening this back to public re-opens the hole by making
     * the unguarded derivation reachable again.
     */
    private static @NonNull List<Row> projectsOf(PermissionResolver.@Nullable Holding holding) {
        Set<UUID> groupIds = new LinkedHashSet<>();
        if (holding != null) {
            for (PermissionResolver.Subject expanded : holding.subjects()) {
                if (expanded.type() == GrantSubjectType.GROUP) {
                    groupIds.add(expanded.id());
                }
            }
            groupIds.addAll(holding.carried().keySet());
        }
        if (groupIds.isEmpty()) {
            return List.of();
        }
        return Models.get(ProjectModel.class).find()
            .where(ProjectModel.GROUP_ID.in(groupIds)).all();
    }

    /**
     * The DIRECT members of a project: every subject holding a positive membership grant of either spelling (whole,
     * or through rights), users and nested groups alike (a group's own members are not expanded -- they reach the
     * project through the resolver's walk, not through a row here). A grant naming a subject type this build does
     * not know is no member it can name, and is left out.
     */
    public static @NonNull List<SubjectTag> directMembersOf(@NonNull Row project) {
        return directMembersOf(List.of(project)).getFirst();
    }

    /**
     * {@link #directMembersOf(Row)} of each project, in order: one read of their groups and one of their membership
     * grants per key chunk, never a read per project.
     */
    public static @NonNull List<List<SubjectTag>> directMembersOf(@NonNull List<Row> projects) {
        List<List<SubjectTag>> members = new ArrayList<>(projects.size());
        for (List<Membership> memberships : membershipsOf(projects)) {
            List<SubjectTag> tags = new ArrayList<>(memberships.size());
            for (Membership membership : memberships) {
                tags.add(membership.subject());
            }
            members.add(List.copyOf(tags));
        }
        return members;
    }

    /**
     * One direct membership of a project.
     *
     * @param throughRights whether it is a membership through rights; else the subject holds the project whole
     */
    public record Membership(@NonNull SubjectTag subject, boolean throughRights) {
    }

    /**
     * The direct memberships of each project, in order, a subject listed once (whole when it holds both spellings):
     * one read of their groups and one of their membership grants per key chunk.
     */
    public static @NonNull List<List<Membership>> membershipsOf(@NonNull List<Row> projects) {
        List<String> permissions = membershipPermissionsOf(projects);
        List<String> asked = new ArrayList<>();
        for (String permission : new LinkedHashSet<>(permissions)) {
            asked.addAll(GroupMembershipToken.spellings(GroupMembershipToken.slugOf(permission)));
        }
        Map<String, Map<SubjectTag, Boolean>> bySlug = new HashMap<>();
        for (List<String> chunk : BlastCollection.batches(asked, OrmConstants.KEY_CHUNK)) {
            for (Row grant : Models.get(GrantModel.class).find().where(GrantModel.PERMISSION.in(chunk)).all()) {
                GrantSubjectType type = GrantSubjectType.fromStored(grant.get(GrantModel.SUBJECT_TYPE));
                UUID id = grant.get(GrantModel.SUBJECT_ID);
                String permission = grant.get(GrantModel.PERMISSION);
                if (Boolean.TRUE.equals(grant.get(GrantModel.VALUE)) && type != null && id != null) {
                    bySlug.computeIfAbsent(GroupMembershipToken.slugOf(permission), key -> new LinkedHashMap<>())
                        .merge(new SubjectTag(type, id), GroupMembershipToken.isThroughRights(permission),
                            (a, b) -> a && b);
                }
            }
        }
        List<List<Membership>> members = new ArrayList<>(projects.size());
        for (String permission : permissions) {
            List<Membership> memberships = new ArrayList<>();
            bySlug.getOrDefault(GroupMembershipToken.slugOf(permission), Map.of())
                .forEach((subject, rights) -> memberships.add(new Membership(subject, rights)));
            members.add(List.copyOf(memberships));
        }
        return members;
    }

    // -- ownership moves ------------------------------------------------------

    /**
     * Move a record INTO a project: every existing {@code manage} grant on it is
     * revoked and the project's group becomes the one manage holder, so sameOwner,
     * the quota derivation and placement all flip in the same write. Callers gate
     * this (admin action / validated adoption) -- the move itself is mechanism.
     */
    public static void adoptRecord(@NonNull Row project, @NonNull Identifier model,
                                   @NonNull Object recordId) {
        String subject = subjectOf(project);
        for (Row grant : RecordGrants.listForRecord(model, recordId)) {
            if (!HohenheimCapabilities.MANAGE.equals(grant.get(RecordGrantModel.CAPABILITY))) {
                continue;
            }
            String type = grant.get(RecordGrantModel.SUBJECT_TYPE);
            UUID id = grant.get(RecordGrantModel.SUBJECT_ID);
            // The project's own row survives only when it is an ALLOW (provenance
            // intact). A stored DENY must be revoked like any other row: a deny is
            // STICKY (grant(true) over one is a documented silent no-op), so keeping
            // it would report adoption while the project cannot manage the record.
            if (subject.equals(GrantSubjects.tokenOf(grant))
                    && Boolean.TRUE.equals(grant.get(RecordGrantModel.VALUE))) {
                continue;
            }
            GrantSubjectType subjectType = GrantSubjectType.fromStored(type);
            if (subjectType == null || id == null) {
                // A stored type this build does not know: leave it exactly where it is
                // rather than guess what revoking it would mean.
                continue;
            }
            RecordGrants.revoke(subjectType, id, model, recordId, HohenheimCapabilities.MANAGE);
        }
        UUID groupId = project.get(ProjectModel.GROUP_ID);
        Row planted = RecordGrants.grant(GrantSubjectType.GROUP, groupId, model, recordId,
            HohenheimCapabilities.MANAGE, true);
        // grant() reports a refused allow by RETURNING the winning deny row rather
        // than throwing (the raced-deny contract). Adoption moved ownership above, so
        // finishing without the manage grant would strand the record with NO manage
        // holder -- that must be loud, never a silent success.
        if (!Boolean.TRUE.equals(planted.get(RecordGrantModel.VALUE))) {
            throw new IllegalStateException("project adoption could not plant the manage"
                + " grant on " + model + "#" + recordId + ": a deny landed concurrently");
        }
    }

    // -- group lifecycle (called by ProjectGuards hooks) ----------------------

    /** Create the project's backing permission group; slug from the name, unique. */
    static @NonNull UUID createGroupFor(@NonNull String projectName) {
        Model groups = Models.get(PermissionGroupModel.class);
        String base = GROUP_SLUG_PREFIX + safeSlug(projectName);
        String slug = base;
        int attempt = 2;
        while (groups.find().where(PermissionGroupModel.SLUG.eq(slug)).first() != null) {
            slug = base + "-" + attempt++;
        }
        Row group = groups.createEmptyRow();
        group.set(PermissionGroupModel.SLUG, slug);
        group.set(PermissionGroupModel.TITLE, projectName);
        group.set(PermissionGroupModel.DESCRIPTION, managedDescription(projectName));
        groups.save(group);
        return group.get(PermissionGroupModel.ID);
    }

    /** Keep the group's TITLE and provenance mirroring a renamed project (the slug never moves). */
    static void syncGroupTitle(@NonNull UUID groupId, @NonNull String projectName) {
        Row group = Models.get(PermissionGroupModel.class).findById(groupId);
        if (group == null) {
            return;
        }
        String description = managedDescription(projectName);
        if (projectName.equals(group.get(PermissionGroupModel.TITLE))
                && description.equals(group.get(PermissionGroupModel.DESCRIPTION))) {
            return;
        }
        group.set(PermissionGroupModel.TITLE, projectName);
        group.set(PermissionGroupModel.DESCRIPTION, description);
        Models.get(PermissionGroupModel.class).save(group);
    }

    /**
     * The provenance sentence a project-owned role carries in the roles list.
     *
     * AIDEV-NOTE: resolved in the SERVER default locale, not the creating operator's --
     * this is stored data sitting beside the project name, and a description whose
     * language depended on who happened to create the project would read as noise. The
     * roles list ALSO states the provenance per viewer, through the {@code RoleOwner}
     * this tier registers; this stored copy is what a reader outside that surface (a
     * grants export, a direct query) sees. The DELETE refusal -- now both the hidden
     * affordance and the {@code ProjectGuards} hook -- is what makes the sentence true.
     */
    private static @NonNull String managedDescription(@NonNull String projectName) {
        Microcopy copy = managedByCopy(projectName);
        try {
            return copy.resolve(LocaleChain.of(RouteLocales.get().getDefaultLocale()),
                Zenit.getMessageResolver());
        } catch (RuntimeException unbooted) {
            return copy.key();
        }
    }

    /**
     * THE provenance sentence of a project-owned role, unresolved: the stored
     * description resolves it once in the server locale, the roles surface resolves it
     * per viewer through {@code ProjectRoleOwner}.
     */
    static @NonNull Microcopy managedByCopy(@NonNull String projectName) {
        return HohenheimMicrocopy.ROLE.of("managed_by_project")
            .withArg("name", projectName);
    }

    /** The project whose backing auth group this is, if any. */
    public static @Nullable Row projectForGroup(@NonNull UUID groupId) {
        return Models.get(ProjectModel.class).findFirst(ProjectModel.GROUP_ID, groupId);
    }

    /**
     * Tear down a deleted project's auth footprint: membership grants, record grants
     * held by the group, and the group row itself. Explicit, because nothing else
     * would -- the InstanceService.destroy lesson: cleanup that must happen needs a
     * call, never an assumed hook.
     */
    static void removeGroupFor(@NonNull UUID groupId) {
        Row group = Models.get(PermissionGroupModel.class).findById(groupId);
        String slug = group == null ? null : group.get(PermissionGroupModel.SLUG);
        // A slug-less group names no membership token, so there is nothing to sweep.
        if (slug != null) {
            List<String> permissions = GroupMembershipToken.spellings(slug);
            List<UUID> doomed = new ArrayList<>();
            for (Row grant : Models.get(GrantModel.class).find()
                    .where(GrantModel.PERMISSION.in(permissions)).all()) {
                doomed.add(grant.get(GrantModel.ID));
            }
            for (UUID grantId : doomed) {
                Models.get(GrantModel.class).delete(grantId);
            }
        }
        RecordGrants.revokeAllForSubject(GrantSubjectType.GROUP, groupId);
        // The rights its people held on the group's own row go with it.
        RecordGrants.revokeAllForRecord(PermissionGroupModel.MODEL_ID, groupId);
        if (group != null) {
            Models.get(PermissionGroupModel.class).delete(groupId);
        }
    }

    /**
     * The records a project still owns, per model: used by the delete guard.
     */
    static int ownedRecordCount(@NonNull UUID groupId) {
        int count = 0;
        for (Row grant : RecordGrants.listForSubject(GrantSubjectType.GROUP, groupId)) {
            if (HohenheimCapabilities.MANAGE.equals(grant.get(RecordGrantModel.CAPABILITY))) {
                count++;
            }
        }
        return count;
    }

    /** The environments of a project (delete guard + pickers). */
    static long environmentCount(int projectId) {
        return Models.get(EnvironmentModel.class).find()
            .where(EnvironmentModel.PROJECT_ID.eq(projectId)).count();
    }

    /**
     * The name half of a NEW project group's slug.
     *
     * AIDEV-NOTE: protoblast's SlugText.slugify, the one fold every slug uses. It folds a few letters
     * the old BlastString.slug dropped (a German sharp s becomes "ss"), which is safe only
     * because a group slug is minted ONCE at creation and never recomputed (a rename keeps
     * it, see syncGroupTitle): every existing project keeps the slug it was created with.
     */
    private static @NonNull String safeSlug(@NonNull String name) {
        String slug = SlugText.slugify(name);
        return slug.isEmpty() ? "unnamed" : slug;
    }
}
