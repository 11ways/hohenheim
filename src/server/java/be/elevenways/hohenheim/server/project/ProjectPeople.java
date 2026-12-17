package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.ProjectInvitationModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.zenit.auth.EmailAddresses;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.GroupMembershipToken;
import be.elevenways.zenit.auth.model.GroupDoorPrincipal;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.AccountAddresses;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.Invitations;
import be.elevenways.zenit.auth.server.OwnedGrants;
import be.elevenways.zenit.auth.server.PermissionResolver;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * A project's people and the role each holds ({@link ProjectRoles}): who they are, and setting a person's role by
 * his address, changing it and removing him, as a Manager of the project or the operator.
 *
 * AIDEV-NOTE: a person is a membership through rights of the project's group plus the rights record grants it holds
 * on that group's own row; both are written here and nowhere else (the row's one OwnedGrants writer). The rights go
 * through RecordSharing's policy, so
 * GrantAdministration's rules hold unchanged: only a holder of the row's sharing capability (manage: a Manager) or the
 * operator hands rights on, never beyond what he holds himself, and never to himself. A whole membership (the
 * spelling of before roles, which the project adoption and the operator's roles editor write) keeps exactly the
 * authority it always had, the project group's walk (manage on what the project holds: no files, backups, snapshots
 * or shell), and holds no role: it may create into the project as before, it may not manage its people, and a Manager
 * or the operator gives it a role (which ends the whole membership). Every change of a project's people holds the
 * project's people fence until its transaction ends, so the last-Manager guard's read and the write it allows are one
 * step for every rival.
 * AIDEV-NOTE: anyone a Manager adds who is not one of the project's people yet is INVITED, whether the address had an
 * account or not (ProjectInvitationModel): he holds no grant, People shows only the address typed, and he joins with
 * exactly the role picked when he accepts ({@link #accept}), on the authority of the Manager who invited him as that
 * Manager holds the project then, judged at its address. The operator's own add on the main address stays direct.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectPeople {

    /** The entry a refusal of a people change lands on. */
    public static final String ENTRY_NAME = "role";

    /** The entry a refusal of giving a service account a role lands on. */
    public static final String SERVICE_ENTRY_NAME = "service";

    /** One fence per project: every change of its people holds it until its transaction ends. */
    private static final LeaseKeys FENCE = LeaseKeys.declareLeaf(HohenheimIds.id("project_people"),
        "hohenheim_project_people_");

    /** The one writer of rights on a project group's row: People's rules hold for every change of them. */
    private static final OwnedGrants WRITER = OwnedGrants.create();

    /**
     * One person of a project.
     *
     * @param role      the role it holds, or is invited to; null for a whole member, and for a membership through
     *                  rights whose rights no role recognises (it holds nothing)
     * @param picks     the rights picked for it, for a role whose rights are picked
     * @param whole     whether it holds the project whole (a member of before roles)
     * @param invitedAs the address it was invited by while it is invited and holds nothing yet, else null
     */
    public record Person(int projectId, @NonNull UUID groupId, @NonNull SubjectTag subject,
                         ProjectRoles.@Nullable Role role, @NonNull List<ProjectRoles.Right> picks, boolean whole,
                         @Nullable String invitedAs) {

        public Person {
            picks = List.copyOf(picks);
        }

        /** @return whether it is invited and holds nothing of the project until it accepts */
        public boolean invited() {
            return this.invitedAs != null;
        }
    }

    private ProjectPeople() {
    }
    /**
     * @return the declaration of the permission group model as grantable: its rows' rights are a project's people's,
     *         written here alone, so the generic sharing surfaces neither open on nor change them
     */
    public static @NonNull GrantableModel grantable() {
        return GrantableModel.of(PermissionGroupModel.MODEL_ID).writtenOnlyBy(WRITER);
    }


    /**
     * The role the principal holds in the project, read through its grant holding.
     *
     * @return the role, null for no member, a whole member, a member holding no role, and a principal that is no
     *         account
     */
    public static ProjectRoles.@Nullable Role roleOf(@NonNull AccessContext ctx, @NonNull Row project) {
        UUID group = project.get(ProjectModel.GROUP_ID);
        return group == null ? null : roleOf(ctx, group);
    }

    /** {@link #roleOf(AccessContext, Row)} by the project's group, reading no project row. */
    public static ProjectRoles.@Nullable Role roleOf(@NonNull AccessContext ctx, @NonNull UUID group) {
        PermissionResolver.Holding holding = PermissionResolver.holding(ctx.principal());
        return holding == null ? null : roleOf(holding, group);
    }

    private static ProjectRoles.@Nullable Role roleOf(PermissionResolver.@NonNull Holding holding,
                                                      @NonNull UUID group) {
        return holdsWhole(holding, group) ? null : ProjectRoles.roleOf(holding.carried().get(group));
    }

    /** @return whether the principal holds the project's group whole: a member of before roles */
    public static boolean holdsWhole(@NonNull AccessContext ctx, @NonNull UUID group) {
        PermissionResolver.Holding holding = PermissionResolver.holding(ctx.principal());
        return holding != null && holdsWhole(holding, group);
    }

    private static boolean holdsWhole(PermissionResolver.@NonNull Holding holding, @NonNull UUID group) {
        for (PermissionResolver.Subject subject : holding.subjects()) {
            if (subject.type() == GrantSubjectType.GROUP && subject.id().equals(group)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the context may set, change and remove the project's people: the operator, or a Manager */
    public static boolean mayManagePeople(@NonNull AccessContext ctx, @NonNull Row project) {
        UUID group = project.get(ProjectModel.GROUP_ID);
        return group != null && mayManagePeople(ctx, group);
    }

    /** {@link #mayManagePeople(AccessContext, Row)} by the project's group, reading no project row. */
    public static boolean mayManagePeople(@NonNull AccessContext ctx, @NonNull UUID group) {
        if (HohenheimAccess.isAdmin(ctx)) {
            return true;
        }
        PermissionResolver.Holding holding = PermissionResolver.holding(ctx.principal());
        return holding != null && managesPeople(holding, group);
    }

    private static boolean managesPeople(PermissionResolver.@NonNull Holding holding, @NonNull UUID group) {
        ProjectRoles.Role role = roleOf(holding, group);
        return role != null && role.mayManagePeople();
    }

    /**
     * The projects among these whose people the context may read: the operator's every one, a Manager's, and a whole
     * member's (the roster every member of before roles always read, its verbs still a Manager's alone). One reading
     * of the context's authority for the lot.
     */
    public static @NonNull List<Row> peopleReadableAmong(@NonNull AccessContext ctx, @NonNull List<Row> projects) {
        return among(ctx, projects, true);
    }

    /** @return the projects among these whose people the context may set, change and remove; one reading, as above */
    public static @NonNull List<Row> peopleManagedAmong(@NonNull AccessContext ctx, @NonNull List<Row> projects) {
        return among(ctx, projects, false);
    }

    private static @NonNull List<Row> among(@NonNull AccessContext ctx, @NonNull List<Row> projects,
                                            boolean reading) {
        boolean admin = HohenheimAccess.isAdmin(ctx);
        PermissionResolver.Holding holding = admin ? null : PermissionResolver.holding(ctx.principal());
        List<Row> kept = new ArrayList<>();
        for (Row project : projects) {
            UUID group = project.get(ProjectModel.GROUP_ID);
            if (group != null && (admin || holding != null
                    && (managesPeople(holding, group) || reading && holdsWhole(holding, group)))) {
                kept.add(project);
            }
        }
        return List.copyOf(kept);
    }

    /**
     * The people of each project, in order: their memberships, then the ones invited; read in one read of the
     * memberships per key chunk, one of the rights and one of the invitations.
     */
    public static @NonNull List<List<Person>> peopleOf(@NonNull List<Row> projects) {
        List<List<Projects.Membership>> memberships = Projects.membershipsOf(projects);
        Set<String> groups = new LinkedHashSet<>();
        for (Row project : projects) {
            groups.add(String.valueOf((Object) project.get(ProjectModel.GROUP_ID)));
        }
        Map<String, Set<String>> rights = rightsOf(new ArrayList<>(groups));
        Map<Integer, List<Row>> invitations = invitationsOf(projects);
        List<List<Person>> people = new ArrayList<>(projects.size());
        for (int i = 0; i < projects.size(); i++) {
            Row project = projects.get(i);
            UUID group = project.get(ProjectModel.GROUP_ID);
            List<Person> persons = new ArrayList<>();
            Set<SubjectTag> listed = new HashSet<>();
            for (Projects.Membership membership : memberships.get(i)) {
                listed.add(membership.subject());
                if (!membership.throughRights()) {
                    persons.add(new Person(project.get(ProjectModel.ID), group, membership.subject(), null, List.of(),
                        true, null));
                    continue;
                }
                Set<String> held = rights.getOrDefault(group + "|" + membership.subject().token(), Set.of());
                ProjectRoles.Role role = ProjectRoles.roleOf(held);
                List<ProjectRoles.Right> picks = role != null && role.picksRights()
                    ? Objects.requireNonNull(ProjectRoles.picksOf(held)) : List.of();
                persons.add(new Person(project.get(ProjectModel.ID), group, membership.subject(), role, picks,
                    false, null));
            }
            for (Row invitation : invitations.getOrDefault((Integer) project.get(ProjectModel.ID), List.of())) {
                SubjectTag subject = new SubjectTag(GrantSubjectType.USER, invitation.get(ProjectInvitationModel.USER_ID));
                if (listed.add(subject)) {
                    persons.add(new Person(project.get(ProjectModel.ID), group, subject,
                        ProjectRoles.byKey(invitation.get(ProjectInvitationModel.ROLE)), picksOf(invitation), false,
                        String.valueOf((Object) invitation.get(ProjectInvitationModel.EMAIL))));
                }
            }
            people.add(List.copyOf(persons));
        }
        return people;
    }

    /** @return the invitations of each project, oldest first, in one read */
    private static @NonNull Map<Integer, List<Row>> invitationsOf(@NonNull List<Row> projects) {
        List<Integer> ids = new ArrayList<>();
        for (Row project : projects) {
            ids.add(project.get(ProjectModel.ID));
        }
        Map<Integer, List<Row>> invitations = new HashMap<>();
        if (ids.isEmpty()) {
            return invitations;
        }
        for (Row invitation : Models.get(ProjectInvitationModel.class).find()
                .where(ProjectInvitationModel.PROJECT_ID.in(ids))
                .orderBy(ProjectInvitationModel.CREATED_AT, SortOrder.ASC).all()) {
            invitations.computeIfAbsent(invitation.get(ProjectInvitationModel.PROJECT_ID), ignored -> new ArrayList<>())
                .add(invitation);
        }
        return invitations;
    }

    /** @return the rights picked in an invitation, in {@link ProjectRoles#RIGHTS}' order */
    private static @NonNull List<ProjectRoles.Right> picksOf(@NonNull Row invitation) {
        String stored = invitation.get(ProjectInvitationModel.RIGHTS);
        List<ProjectRoles.Right> picks = new ArrayList<>();
        if (stored != null) {
            for (String key : stored.split(",")) {
                ProjectRoles.Right right = ProjectRoles.right(key.strip());
                if (right != null) {
                    picks.add(right);
                }
            }
        }
        return picks;
    }

    /** @return the live allowed rights, denies taken off, keyed by group id and subject token */
    private static @NonNull Map<String, Set<String>> rightsOf(@NonNull List<String> groups) {
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        Map<String, Set<String>> denied = new HashMap<>();
        Instant now = Now.instant();
        for (List<String> chunk : BlastCollection.batches(groups, OrmConstants.KEY_CHUNK)) {
            for (Row row : RecordGrants.listForRecords(PermissionGroupModel.MODEL_ID, chunk)) {
                Instant expires = row.get(RecordGrantModel.EXPIRES_AT);
                GrantSubjectType type = GrantSubjectType.fromStored(row.get(RecordGrantModel.SUBJECT_TYPE));
                UUID id = row.get(RecordGrantModel.SUBJECT_ID);
                if (type == null || id == null || (expires != null && !expires.isAfter(now))) {
                    continue;
                }
                String key = row.get(RecordGrantModel.RECORD_ID) + "|" + new SubjectTag(type, id).token();
                (Boolean.TRUE.equals(row.get(RecordGrantModel.VALUE)) ? allowed : denied)
                    .computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(row.get(RecordGrantModel.CAPABILITY));
            }
        }
        allowed.forEach((key, held) -> held.removeAll(denied.getOrDefault(key, Set.of())));
        return allowed;
    }

    /**
     * Gives the person an address names this role in the project: someone of the project gets it instead of his own;
     * anyone else is invited (an unknown address's account made as an account invitation on this project's
     * authority, OwnedGrants.invite, so a Manager invites without the right to create accounts) and holds nothing
     * until he accepts, except on the operator's own add on the main address, which gives it at once. The answer and
     * what People shows are the same whether the address had an account: every refusal comes before the lookup.
     *
     * @return whether the person is invited and holds nothing yet
     * @throws Violations when the address cannot be invited, or the role cannot be given
     */
    public static boolean set(@NonNull AccessContext actor, @NonNull Row project, @Nullable String email,
                              ProjectRoles.@NonNull Role role, @NonNull List<ProjectRoles.Right> picks) {
        Datasource datasource = Models.get(GrantModel.class).getResolvedDatasource();
        return fenced(project, () -> {
            Invitations.Invited person = WRITER.invite(actor, email);
            boolean invited = give(actor, project, new SubjectTag(GrantSubjectType.USER, person.userId()),
                EmailAddresses.typed(email), role, picks);
            // An unknown address is told by its account invitation; an account of it is told here, once committed.
            if (invited && !person.invited()) {
                String projectName = String.valueOf((Object) project.get(ProjectModel.NAME));
                String inviter = nameOf(accountOf(actor));
                datasource.afterCommit(() -> ProjectInvitationNotice.tell(projectName, person.userId(), inviter,
                    role.label()));
            }
            return invited;
        });
    }

    /**
     * The invitation an account holds into the project whose group a door belongs to, answered on the main address's
     * Invitations; the door's refusal page offers it ({@link GroupDoors#INVITATIONS}).
     *
     * @return null when the group is no project's or the account holds no invitation into it
     */
    static GroupDoors.@Nullable Invitation invitationAtDoor(@NonNull UUID account, @NonNull UUID group) {
        Row project = Models.get(ProjectModel.class).find().where(ProjectModel.GROUP_ID.eq(group)).first();
        Row invitation = project == null ? null : invitationOf(project, account);
        ProjectRoles.Role role = invitation == null ? null
            : ProjectRoles.byKey(invitation.get(ProjectInvitationModel.ROLE));
        return role == null ? null : new GroupDoors.Invitation(HohenheimMicrocopy.PROJECT.of("invitation_at_door")
            .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))).withArg("role", role.label()),
            CmsRoutes.list(HohenheimSlugs.MANAGE, HohenheimSlugs.PROJECT_INVITATIONS));
    }

    /** @return the account's name as people see it, its address when it has none; empty for no account */
    private static @NonNull String nameOf(@Nullable UUID account) {
        Row user = account == null ? null : Models.get(UserModel.class).find().where(UserModel.ID.eq(account)).first();
        return user == null ? "" : UserModel.personName(user);
    }

    /**
     * Gives a person of the project a role, or invites a newcomer to his first one ({@link #set}'s rule).
     *
     * @throws Violations when this would leave the project without a Manager, or GrantAdministration refuses the
     *                    rights (the actor's own, more than the actor holds, no Manager)
     */
    public static void setRole(@NonNull AccessContext actor, @NonNull Row project, @NonNull SubjectTag subject,
                               ProjectRoles.@NonNull Role role, @NonNull List<ProjectRoles.Right> picks) {
        fenced(project, () -> give(actor, project, subject, null, role, picks));
    }

    /**
     * Gives a service account a role in the project at once, as a person of it holds one: a service accepts no
     * invitation, so only an administrator gives it one; its Manager or an administrator takes it out
     * ({@link #remove}).
     *
     * AIDEV-NOTE: a service holds grants as a person does (GrantSubjectType.USER.mayHoldGrants), so the role is the
     * same rights on the project group's row and the same membership, read by every gate a person's role is; nothing
     * reads it as a service. A switched-off account is no service and is refused here.
     *
     * @throws Violations {@code service_admin_only} for an actor who is no administrator, {@code service_unknown} for
     *                    an account that is no service, or as {@link #setRole} refuses
     */
    public static void setService(@NonNull AccessContext actor, @NonNull Row project, @NonNull UUID service,
                                  ProjectRoles.@NonNull Role role, @NonNull List<ProjectRoles.Right> picks) {
        if (!HohenheimAccess.isAdmin(actor)) {
            throw Violations.ofField(SERVICE_ENTRY_NAME, service.toString(),
                HohenheimMicrocopy.PROJECT.of("service_admin_only"));
        }
        Row account = Models.get(UserModel.class).find().noCache().where(UserModel.ID.eq(service)).first();
        if (account == null || !UserModel.actsAsService(account)) {
            throw Violations.ofField(SERVICE_ENTRY_NAME, service.toString(),
                HohenheimMicrocopy.PROJECT.of("service_unknown"));
        }
        fenced(project, () -> {
            writeRole(actor, project, new SubjectTag(GrantSubjectType.USER, service), role, picks);
            return null;
        });
    }

    /** @return the person of the project the subject is, as People lists him; null when he is none of them */
    public static @Nullable Person personOf(@NonNull Row project, @NonNull SubjectTag subject) {
        for (Person person : peopleOf(List.of(project)).getFirst()) {
            if (person.subject().equals(subject)) return person;
        }
        return null;
    }

    /**
     * Removes a person from the project: its rights and its membership, or an invited one's invitation.
     *
     * @throws Violations when it is the project's last Manager, or GrantAdministration refuses the change
     */
    public static void remove(@NonNull AccessContext actor, @NonNull Row project, @NonNull SubjectTag subject) {
        fenced(project, () -> {
            writeRemoval(actor, project, subject);
            return null;
        });
    }

    /**
     * Removes the person an address names from the project.
     *
     * @throws Violations when the address names nobody of the project (the same whether an account has it or not),
     *                    or {@link #remove} refuses
     */
    public static void removeByAddress(@NonNull AccessContext actor, @NonNull Row project, @Nullable String email) {
        fenced(project, () -> {
            Person listed = personByAddress(project, email);
            if (listed == null) {
                throw Violations.ofField("email", email, HohenheimMicrocopy.PROJECT.of("person_not_in"));
            }
            writeRemoval(actor, project, listed.subject());
            return null;
        });
    }

    /** @return the person of the project an address names, as People lists him; null when he is none of them */
    public static @Nullable Person personByAddress(@NonNull Row project, @Nullable String email) {
        Row account = AccountAddresses.holder(email);
        return account == null ? null
            : personOf(project, new SubjectTag(GrantSubjectType.USER, account.get(UserModel.ID)));
    }

    /**
     * The invited person's yes: he joins with exactly the role and rights he was invited to, written on the authority
     * of the Manager who invited him as that Manager holds the project now, judged at the project's address.
     *
     * @throws Violations {@code invitation_none} when he holds no invitation of the project, {@code invitation_lapsed}
     *                    when the Manager who sent it may no longer add people to it
     */
    public static void accept(@NonNull AccessContext invitee, @NonNull Row project) {
        fenced(project, () -> {
            Row invitation = invitationOf(invitee, project);
            ProjectRoles.Role role = ProjectRoles.byKey(invitation.get(ProjectInvitationModel.ROLE));
            AccessContext inviter = inviterOf(invitation, project);
            if (role == null || inviter == null || !mayManagePeople(inviter, project)) {
                throw Violations.ofForm(HohenheimMicrocopy.PROJECT.of("invitation_lapsed"));
            }
            Models.get(ProjectInvitationModel.class).delete(invitation.get(ProjectInvitationModel.ID));
            writeRole(inviter, project, new SubjectTag(GrantSubjectType.USER,
                invitation.get(ProjectInvitationModel.USER_ID)), role, picksOf(invitation));
            return null;
        });
    }

    /**
     * The invited person's no: the invitation goes, nothing else.
     *
     * @throws Violations {@code invitation_none} when he holds no invitation of the project
     */
    public static void decline(@NonNull AccessContext invitee, @NonNull Row project) {
        fenced(project, () -> {
            Models.get(ProjectInvitationModel.class).delete(invitationOf(invitee, project)
                .get(ProjectInvitationModel.ID));
            return null;
        });
    }

    /** @return the invitations the context's own account holds, oldest first */
    public static @NonNull List<Row> invitationsHeldBy(@NonNull AccessContext invitee) {
        UUID account = accountOf(invitee);
        return account == null ? List.of() : Models.get(ProjectInvitationModel.class).find()
            .where(ProjectInvitationModel.USER_ID.eq(account))
            .orderBy(ProjectInvitationModel.CREATED_AT, SortOrder.ASC).all();
    }

    /** @throws Violations {@code invitation_none} when the context's account holds no invitation of the project */
    private static @NonNull Row invitationOf(@NonNull AccessContext invitee, @NonNull Row project) {
        UUID account = accountOf(invitee);
        Row invitation = account == null ? null : invitationOf(project, account);
        if (invitation == null) {
            throw Violations.ofForm(HohenheimMicrocopy.PROJECT.of("invitation_none"));
        }
        return invitation;
    }

    private static @Nullable Row invitationOf(@NonNull Row project, @NonNull UUID account) {
        return Models.get(ProjectInvitationModel.class).find()
            .where(ProjectInvitationModel.PROJECT_ID.eq((Integer) project.get(ProjectModel.ID)))
            .and(ProjectInvitationModel.USER_ID.eq(account)).first();
    }

    /** @return the account the context acts as, through a group's door too; null for none */
    private static @Nullable UUID accountOf(@NonNull AccessContext ctx) {
        return ctx.principal() instanceof GroupDoorPrincipal door ? door.account().id()
            : ctx.accountId();
    }

    /** @return the Manager who sent the invitation, as he holds the project at its address; null when he is gone */
    private static @Nullable AccessContext inviterOf(@NonNull Row invitation, @NonNull Row project) {
        UUID inviter = invitation.get(ProjectInvitationModel.INVITED_BY);
        UUID group = project.get(ProjectModel.GROUP_ID);
        Row user = inviter == null ? null : Models.get(UserModel.class).find().where(UserModel.ID.eq(inviter)).first();
        return user == null || group == null ? null : AccessContext.detached(GroupDoors.principal(
            new UserPrincipal(inviter, UserModel.personName(user)), group));
    }

    /**
     * Gives the role at once to someone of the project, or on the operator's own add; invites anyone else.
     *
     * @param address the address the person was named by, null when he was named by his account
     * @return whether he is invited and holds nothing yet
     */
    private static boolean give(@NonNull AccessContext actor, @NonNull Row project, @NonNull SubjectTag subject,
                                @Nullable String address, ProjectRoles.@NonNull Role role,
                                @NonNull List<ProjectRoles.Right> picks) {
        boolean person = false;
        for (Person listed : peopleOf(List.of(project)).getFirst()) {
            person |= !listed.invited() && listed.subject().equals(subject);
        }
        if (person || HohenheimAccess.isAdmin(actor)) {
            writeRole(actor, project, subject, role, picks);
            withdrawInvitation(project, subject);
            return false;
        }
        Set<String> rights = rightsFor(subject, role, picks);
        UUID account = accountOf(actor);
        Row invitation = invitationOf(project, subject.id());
        if (invitation == null) {
            invitation = Models.get(ProjectInvitationModel.class).createEmptyRow();
            invitation.set(ProjectInvitationModel.PROJECT_ID, project.get(ProjectModel.ID));
            invitation.set(ProjectInvitationModel.USER_ID, subject.id());
        }
        if (address != null || invitation.get(ProjectInvitationModel.EMAIL) == null) {
            Row user = address != null ? null
                : Models.get(UserModel.class).find().where(UserModel.ID.eq(subject.id())).first();
            invitation.set(ProjectInvitationModel.EMAIL, address != null ? address
                : user == null ? subject.token() : String.valueOf((Object) user.get(UserModel.EMAIL)));
        }
        invitation.set(ProjectInvitationModel.ROLE, role.key());
        List<String> keys = new ArrayList<>();
        for (ProjectRoles.Right pick : picks) {
            keys.add(pick.key());
        }
        invitation.set(ProjectInvitationModel.RIGHTS, role.picksRights() && !rights.isEmpty()
            ? String.join(",", keys) : null);
        invitation.set(ProjectInvitationModel.INVITED_BY, account);
        Models.get(ProjectInvitationModel.class).save(invitation);
        return true;
    }

    /** Ends the subject's invitation into the project, if any. */
    private static void withdrawInvitation(@NonNull Row project, @NonNull SubjectTag subject) {
        Row invitation = subject.type() == GrantSubjectType.USER ? invitationOf(project, subject.id()) : null;
        if (invitation != null) {
            Models.get(ProjectInvitationModel.class).delete(invitation.get(ProjectInvitationModel.ID));
        }
    }

    /**
     * Runs the change inside a transaction holding the project's people fence until it ends, so a rival change of the
     * same project's people waits for this one's commit and reads what it wrote.
     *
     * @throws DomainRefusal (IN_PROGRESS) when a rival held the fence for the whole wait
     */
    private static <T> T fenced(@NonNull Row project, @NonNull Supplier<T> change) {
        Datasource datasource = Models.get(GrantModel.class).getResolvedDatasource();
        return datasource.inTransaction(() -> {
            if (!Leases.holdUntilTransactionEnds(datasource, FENCE.key(project.get(ProjectModel.ID)),
                    Leases.DEFAULT_WAIT_SECONDS)) {
                throw new DomainRefusal(ZenitRefusalReason.IN_PROGRESS,
                    "another change of the project's people held its fence past the wait");
            }
            return change.get();
        });
    }

    /**
     * @return the rights the role and picks store
     * @throws Violations when the subject is no person or the role does not recognise the picks
     */
    private static @NonNull Set<String> rightsFor(@NonNull SubjectTag subject, ProjectRoles.@NonNull Role role,
                                                  @NonNull List<ProjectRoles.Right> picks) {
        // A role is a person's: a group stores none, so no account ever holds the union of its own role and a
        // group's, and what People says of a person is the whole of what he holds (teams hold none here either:
        // Hohenheim installs no team source, and the row's one writer is this class).
        if (subject.type() != GrantSubjectType.USER) {
            throw Violations.ofField(ENTRY_NAME, subject.token(), HohenheimMicrocopy.PROJECT.of("role_person_only"));
        }
        Set<String> rights = ProjectRoles.rightsOf(role, picks);
        if (!role.recognises(rights)) {
            throw Violations.ofField(ENTRY_NAME, role.key(), HohenheimMicrocopy.PROJECT.of("role_needs_rights"));
        }
        return rights;
    }

    private static void writeRole(@NonNull AccessContext actor, @NonNull Row project, @NonNull SubjectTag subject,
                                  ProjectRoles.@NonNull Role role, @NonNull List<ProjectRoles.Right> picks) {
        Set<String> rights = rightsFor(subject, role, picks);
        if (role != ProjectRoles.MANAGER) {
            requireAnotherManager(project, subject);
        }
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        Map<String, Boolean> cells = new HashMap<>();
        for (String right : ProjectRoles.vocabulary()) {
            cells.put(right, rights.contains(right) ? Boolean.TRUE : null);
        }
        WRITER.setCells(actor, PermissionGroupModel.MODEL_ID, group, subject.type(), subject.id(), cells);
        joinThroughRights(project, subject);
    }

    private static void writeRemoval(@NonNull AccessContext actor, @NonNull Row project, @NonNull SubjectTag subject) {
        for (Person person : peopleOf(List.of(project)).getFirst()) {
            if (person.invited() && person.subject().equals(subject)) {
                withdrawInvitation(project, subject);
                // An unknown address's account, made for this invitation and never used, goes with its last one.
                boolean invitedElsewhere = Models.get(ProjectInvitationModel.class).find()
                    .where(ProjectInvitationModel.USER_ID.eq(subject.id())).first() != null;
                if (!invitedElsewhere) {
                    Invitations.discardIfUnused(subject.id());
                }
                return;
            }
        }
        requireAnotherManager(project, subject);
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        Map<String, Boolean> cells = new HashMap<>();
        for (String right : ProjectRoles.vocabulary()) {
            cells.put(right, null);
        }
        WRITER.setCells(actor, PermissionGroupModel.MODEL_ID, group, subject.type(), subject.id(), cells);
        deleteMemberships(project, subject, true);
    }

    /** @throws Violations when the subject is the project's only Manager */
    private static void requireAnotherManager(@NonNull Row project, @NonNull SubjectTag subject) {
        boolean isManager = false;
        boolean another = false;
        for (Person person : peopleOf(List.of(project)).getFirst()) {
            if (person.role() == ProjectRoles.MANAGER && !person.invited()) {
                if (person.subject().equals(subject)) {
                    isManager = true;
                } else {
                    another = true;
                }
            }
        }
        if (isManager && !another) {
            throw Violations.ofField(ENTRY_NAME, subject.token(), HohenheimMicrocopy.PROJECT.of("last_manager"));
        }
    }

    /** Makes the subject's membership one through rights, its whole one (if any) gone. */
    private static void joinThroughRights(@NonNull Row project, @NonNull SubjectTag subject) {
        String slug = Objects.requireNonNull(GroupMembershipToken.slugOf(Projects.membershipPermissionOf(project)));
        deleteMemberships(project, subject, false);
        boolean member = Models.get(GrantModel.class).find()
            .where(GrantModel.SUBJECT_TYPE.eq(subject.type().key()))
            .and(GrantModel.SUBJECT_ID.eq(subject.id()))
            .and(GrantModel.PERMISSION.eq(GroupMembershipToken.throughRights(slug)))
            .and(GrantModel.VALUE.eq(true))
            .first() != null;
        if (!member) {
            GrantService.createDirectGrant(subject.type(), subject.id(), GroupMembershipToken.throughRights(slug),
                true);
        }
    }

    /** Deletes the subject's whole membership of the project, and with {@code throughRights} that one too. */
    private static void deleteMemberships(@NonNull Row project, @NonNull SubjectTag subject, boolean throughRights) {
        String whole = Projects.membershipPermissionOf(project);
        List<String> permissions = new ArrayList<>(List.of(whole));
        if (throughRights) {
            permissions.add(GroupMembershipToken.throughRights(Objects.requireNonNull(
                GroupMembershipToken.slugOf(whole))));
        }
        List<UUID> doomed = new ArrayList<>();
        for (Row grant : Models.get(GrantModel.class).find()
                .where(GrantModel.SUBJECT_TYPE.eq(subject.type().key()))
                .and(GrantModel.SUBJECT_ID.eq(subject.id()))
                .and(GrantModel.PERMISSION.in(permissions)).all()) {
            doomed.add(grant.get(GrantModel.ID));
        }
        for (UUID grantId : doomed) {
            Models.get(GrantModel.class).delete(grantId);
        }
        if (!doomed.isEmpty()) {
            PermissionResolver.forgetAuthority();
        }
    }
}
