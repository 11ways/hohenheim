package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.ProjectInvitationModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.auth.AuthTemplateIds;
import be.elevenways.zenit.auth.cms.AuthPersonCell;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.Accounts;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.auth.server.AuthMail;
import be.elevenways.zenit.auth.server.cms.AuthAdminParts;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ListScope;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.edit.FieldFormEntryDefaults;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.routing.Door;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.operation.SubjectReadPath;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A project's People: each person with the role he holds and, for a Helper, his rights in their plain groups, and the
 * operations on them (set a person's role by his address, which adds him when he is not in yet; change a listed
 * person's role; remove him). The People tab of a project's operator page, the People entry of /manage, which at a
 * project's address is that project's People for its Managers, the assistant's {@code project_person_set}, and the
 * people lines of a project's {@code read}.
 *
 * AIDEV-NOTE: one list and one writer (ProjectPeople) for both panels and the tools; who may is ProjectPeople's one
 * rule (the operator, or a Manager of the project), and what a change may give is GrantAdministration's (through
 * ProjectPeople). A person has no code, so a tool names him by the project's code and his address ({@link #SET}, its
 * remove included, as ban_set names a ban); the row verbs are the panel's own and kept from assistants. A reader sees
 * the people of the projects he manages the people of, and a whole member (of before roles) his project's roster as he
 * always did, never another project's. User and project names are verbatim; headings, roles and rights are localized.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class ProjectMembershipParts {

    /**
     * One person of one project.
     *
     * @param person  the person as a list row draws him: face, name and address; an invited one by the typed address
     *                alone
     * @param picks   the keys of the rights picked for him ({@link ProjectRoles#RIGHTS}), for a role whose rights are
     *                picked
     * @param invited whether he is invited and holds nothing yet
     */
    public record Membership(@NonNull String key, int projectId, @NonNull UUID groupId, @NonNull String projectName,
                             @NonNull String subjectType, @NonNull UUID subjectId, @NonNull String member,
                             @NonNull AuthPersonCell person, @Nullable String role, @Nullable Microcopy may,
                             @NonNull List<String> picks, boolean invited) {}

    private static final StringField PROJECT = StringField.builder("project")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project")).build();
    private static final StringField MEMBER = StringField.builder("member")
        .label(HohenheimMicrocopy.PROJECT.of("person")).build();
    private static final EnumField ROLE = roleField(EnumField.builder("role")
        .label(HohenheimMicrocopy.PROJECT.of("role")));
    private static final String MAY_COLUMN = "may";
    /** The person as a row draws him (zenit-auth's person cell); the member field stays for search and filters. */
    private static final String PERSON_COLUMN = "person";
    /** The role in its own quiet word, never a coloured badge (board FO135 People). */
    private static final String ROLE_COLUMN = "role_word";

    private static final StorePages<Membership> PAGES = new StorePages<>() {
        @Override public @NonNull List<Field<?, ?>> fields() { return List.of(PROJECT, MEMBER, ROLE); }
        @Override public @NonNull RecordPage<Membership> page(TableView.@NonNull Applied<Membership> applied,
                                                               @NonNull AccessContext access) {
            // Someone in a project whose people he may not read (a Helper opening People by its address) is refused,
            // never shown an empty list while the project has people.
            if (peopleProjects(access).isEmpty() && !Projects.visibleTo(access).isEmpty()) {
                throw new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "the reader reads no project's people");
            }
            return inMemory(applied, memberships(access), ProjectMembershipParts::cell, access);
        }
    };

    /** The subject of a change and a removal: one person of one project, as {@code <project id>:<subject>}. */
    static final SubjectType<Membership> SUBJECT = SubjectType.of(HohenheimIds.id("project_membership"),
        Membership.class, Membership::key);

    /** Whoever signs in, or a credential covering the people of a project: the authorizer judges the project. */
    private static final OperationGate GATE = OperationGate.credentialScope(PermissionGroupModel.MODEL_ID,
        HohenheimCapabilities.MANAGE);

    /** The set's argument naming the project, by its code on a tool. */
    private static final String PROJECT_ARGUMENT = "project";
    private static final String REMOVE_ARGUMENT = "remove";

    private static final FormEntry PROJECT_INPUT = OperationForms.recordChoice(PROJECT_ARGUMENT,
        HohenheimMicrocopy.HOHENHEIM_FIELD.of("project"), HohenheimMicrocopy.PROJECT.of("person_project_help"),
        ProjectModel.MODEL_ID, OptionSource.dynamic(context -> projectOptions(context.accessContext())), false);
    private static final StringField EMAIL = StringField.builder("email")
        .label(HohenheimMicrocopy.PROJECT.of("person_email"))
        .help(HohenheimMicrocopy.PROJECT.of("person_email_help")).build();
    /** A service account in a person's place, by its name: offered to an administrator alone, who alone gives one. */
    private static final StringField SERVICE = StringField.builder(ProjectPeople.SERVICE_ENTRY_NAME)
        .label(HohenheimMicrocopy.PROJECT.of("person_service"))
        .help(HohenheimMicrocopy.PROJECT.of("person_service_help")).build();
    private static final EnumField ROLE_INPUT = roleField(EnumField.builder("role")
        .label(HohenheimMicrocopy.PROJECT.of("role"))
        .help(HohenheimMicrocopy.PROJECT.of("role_help")));
    /** The role a change gives someone already listed: the add's help speaks of inviting, which a change never does. */
    private static final EnumField ROLE_CHANGE = roleField(EnumField.builder(ROLE_INPUT.getName())
        .label(HohenheimMicrocopy.PROJECT.of("role"))
        .help(HohenheimMicrocopy.PROJECT.of("role_change_help")));
    private static final BooleanField REMOVE_INPUT = BooleanField.builder(REMOVE_ARGUMENT).defaultValue(false)
        .label(HohenheimMicrocopy.PROJECT.of("person_remove"))
        .help(HohenheimMicrocopy.PROJECT.of("person_remove_help")).build();

    /** The choice that is no right of a choice among several (Files: none). */
    private static final String NO_RIGHT = "none";

    // The Add dialog says the chosen role's words under its choice, the role card's own (ProjectRoles.Role
    // .description), in its help's place on screen; a tool keeps the help. A change keeps its own short help.
    private static final FormSpec SET_FORM = withRights(FormSpec.builder().add(PROJECT_INPUT).add(EMAIL)
        .add(Select.of(SERVICE).options(OptionSource.dynamic(context -> serviceOptions(context.accessContext())))
            .build())
        .add(roleChoice(ROLE_INPUT, true))).add(REMOVE_INPUT).build();
    private static final FormSpec ROLE_FORM = withRights(FormSpec.builder().add(roleChoice(ROLE_CHANGE, false)))
        .build();

    /**
     * The set form, one component per form entry as the operation boot check requires (a Helper's rights are
     * {@link ProjectRoles#CHOICES}, by their keys: the boot check holds the two together).
     *
     * @param project the project's id, none at a project's address (the address's own)
     * @param service the name of a service account, named instead of a person's address
     */
    public record SetInput(@Nullable String project, @Nullable String email, @Nullable String service,
                           @Nullable String role, @Nullable Boolean console_power, @Nullable String files,
                           @Nullable Boolean backups, @Nullable Boolean config, @Nullable Boolean shell,
                           @Nullable Boolean commands, @Nullable Boolean remove) {
    }

    /** The role form, one component per form entry. */
    public record RoleInput(@Nullable String role, @Nullable Boolean console_power, @Nullable String files,
                            @Nullable Boolean backups, @Nullable Boolean config, @Nullable Boolean shell,
                            @Nullable Boolean commands) {
    }

    /**
     * Gives the person an address names, or a service account its name names, a role in a project, adding him when he
     * is not in it yet, or removes him.
     */
    public static final Operation<Void, SetInput, Microcopy> SET = Operation.declare(
            HohenheimIds.id("project_person_set"))
        .happened(HohenheimActivityAction.PROJECT_PERSON_CHANGED.happened())
        .label(HohenheimMicrocopy.PROJECT.of("person_add"))
        .description(HohenheimMicrocopy.PROJECT.of("person_set_description"))
        .icon(Icon.of("user-plus"))
        .noSubject()
        .gate(GATE)
        .input(OperationInput.of(SET_FORM, SetInput.class, values -> new SetInput(
            values.get(PROJECT_ARGUMENT) == null ? null : String.valueOf(values.get(PROJECT_ARGUMENT)),
            values.get(EMAIL.getName()) instanceof String email ? email : null,
            values.get(SERVICE.getName()) instanceof String service ? service : null,
            values.get(ROLE_INPUT.getName()) instanceof String role ? role : null,
            picked(values, "console_power"), chosen(values, "files"), picked(values, "backups"),
            picked(values, "config"), picked(values, "shell"), picked(values, "commands"),
            picked(values, REMOVE_ARGUMENT))))
        .result(Microcopy.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Gives a listed person of a project another role, or other rights. */
    public static final Operation<Membership, RoleInput, String> CHANGE = Operation.declare(
            HohenheimIds.id("project_person_role"))
        .happened(HohenheimActivityAction.PROJECT_PERSON_CHANGED.happened())
        .label(HohenheimMicrocopy.PROJECT.of("person_change"))
        .icon(Icon.of("pen-to-square"))
        .one(SUBJECT)
        .notForAssistants(KeptFromAssistants.PROJECT_PERSON)
        .gate(GATE)
        .input(OperationInput.of(ROLE_FORM, RoleInput.class, values -> new RoleInput(
            values.get(ROLE_INPUT.getName()) instanceof String role ? role : null,
            picked(values, "console_power"), chosen(values, "files"), picked(values, "backups"),
            picked(values, "config"), picked(values, "shell"), picked(values, "commands"))))
        .result(String.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Removes a listed person from a project: his rights and his membership. */
    public static final Operation<Membership, Void, String> REMOVE = Operation.declare(
            HohenheimIds.id("project_person_remove"))
        .happened(HohenheimActivityAction.PROJECT_PERSON_CHANGED.happened())
        .label(HohenheimMicrocopy.PROJECT.of("person_remove"))
        .icon(Icon.of("xmark"))
        .one(SUBJECT)
        .notForAssistants(KeptFromAssistants.PROJECT_PERSON)
        .gate(GATE)
        .result(String.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** The people of each project, as this request read them: a row's verbs never read the list again. */
    private static final IdentifierKey<Map<Integer, List<Membership>>> READ_PEOPLE =
        IdentifierKey.of("hohenheim", "project_people_read");

    /** The read of a change's and a removal's subjects: the request's one read of their projects' people. */
    private static final SubjectReadPath<Membership> READ = SubjectReadPath.of(
        HohenheimIds.id("project_membership_read"), SUBJECT, access -> true, ProjectMembershipParts::loadAll);

    static {
        OperationHandlers.loader(SUBJECT, key -> loadAll(List.of(key), null).get(key));
        OperationHandlers.attach(SET)
            .authorize((none, input, access) -> {
                // Offered (no input yet) to whoever manages some project's people; a submit judges the project it names.
                Row project = input == null ? null : projectOf(input.project(), access);
                boolean may = input == null
                    ? !ProjectPeople.peopleManagedAmong(access, peopleProjects(access)).isEmpty()
                    : project != null && ProjectPeople.mayManagePeople(access, project);
                return may ? null
                    : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no project whose people the caller manages");
            })
            .handle(call -> {
                SetInput input = Objects.requireNonNull(call.input(), "the set form is the input");
                AccessContext access = Objects.requireNonNull(call.access(), "a set has its caller");
                Row project = Objects.requireNonNull(projectOf(input.project(), access), "authorized above");
                boolean byAddress = input.email() != null && !input.email().isBlank();
                boolean byService = input.service() != null && !input.service().isBlank();
                if (byAddress == byService) {
                    throw Violations.ofForm(HohenheimMicrocopy.PROJECT.of("person_or_service"));
                }
                if (byService) {
                    return setService(input, access, project);
                }
                String email = String.valueOf(input.email());
                // The act names the person and the project before the write, so it heads the act's lines (S5.6).
                told(project, email, Boolean.TRUE.equals(input.remove()));
                if (Boolean.TRUE.equals(input.remove())) {
                    ProjectPeople.removeByAddress(access, project, input.email());
                    return HohenheimMicrocopy.PROJECT.of("person_removed").withArg("name", email);
                }
                // A patch for someone already listed: a role or a right the call does not name stays as it is.
                ProjectPeople.Person listed = ProjectPeople.personByAddress(project, input.email());
                ProjectRoles.Role role = roleKept(input, listed);
                boolean invited = ProjectPeople.set(access, project, input.email(), role, picksKept(input, listed));
                // How the person gets in is said alike for an address with an account and one without (the answer
                // never tells them apart): an invitation mail, or, where none can reach the address, an
                // administrator's resend.
                return HohenheimMicrocopy.PROJECT.of(!invited ? "person_set"
                        : AuthMail.canMail(email) ? "person_invited" : "person_invited_unmailed")
                    .withArg("email", email).withArg("role", role.label());
            });
        OperationHandlers.attach(CHANGE)
            .readPath(READ)
            .authorize(ProjectMembershipParts::managesPeopleOf)
            .handle(call -> {
                RoleInput input = Objects.requireNonNull(call.input(), "the role form is the input");
                Membership person = call.subject();
                told(projectRow(person), person.member(), false);
                ProjectPeople.setRole(Objects.requireNonNull(call.access(), "a change has its caller"),
                    projectRow(person), tagOf(person), roleOf(input.role()), picks(input.console_power(),
                        input.files(), input.backups(), input.config(), input.shell(), input.commands()));
                return person.member();
            });
        OperationHandlers.attach(REMOVE)
            .readPath(READ)
            .authorize(ProjectMembershipParts::managesPeopleOf)
            .handle(call -> {
                Membership person = call.subject();
                told(projectRow(person), person.member(), true);
                ProjectPeople.remove(Objects.requireNonNull(call.access(), "a removal has its caller"),
                    projectRow(person), tagOf(person));
                return person.member();
            });
        // A project's read: its people, then what it may use (one reader per model).
        RecordReadLines.register(ProjectModel.MODEL_ID, ProjectMembershipParts.class, (keys, access) -> {
            Map<String, List<RecordReadLines.Line>> lines = readLines(keys, access);
            ProjectAllowanceParts.readLines(keys, access).forEach((key, more) ->
                lines.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(more));
            return lines;
        });
    }

    /** The People tab of a project's operator page. */
    static @NonNull ChildList<Row> adminMembers() {
        return ChildList.<Row>of(admin())
            .icon(Icon.of("users"))
            .label(HohenheimMicrocopy.PROJECT.of("people"))
            .hide(HohenheimSlugs.PROJECT_MEMBERS, PROJECT.getName())
            // The roles card under the people, as at the project's address (board FO135 Project-People).
            .widgets(ProjectMembershipParts::rolesCardOf)
            .bandBelow();
    }

    /** The People tab of a project's /manage page. */
    static @NonNull ChildList<Row> manageMembers() {
        return ChildList.<Row>of(manage())
            .icon(Icon.of("users"))
            .label(HohenheimMicrocopy.PROJECT.of("people"))
            .hide(HohenheimSlugs.PROJECT_MEMBERS, PROJECT.getName());
    }

    private ProjectMembershipParts() {}

    /**
     * The set naming a service account by its name instead of a person's address: given its role at once by an
     * administrator, or taken out by whoever manages the project's people.
     *
     * @throws Violations {@code service_admin_only} giving one as no administrator, {@code service_unknown} for a name
     *                    no service carries or several do, {@code service_not_in} taking out one not in the project
     */
    private static @NonNull Microcopy setService(@NonNull SetInput input, @NonNull AccessContext access,
                                                 @NonNull Row project) {
        String name = Objects.requireNonNull(input.service()).strip();
        boolean remove = Boolean.TRUE.equals(input.remove());
        // Who may give one is judged before the name is looked up, so a refusal says nothing of which names exist.
        if (!remove && !HohenheimAccess.isAdmin(access)) {
            throw Violations.ofField(SERVICE.getName(), name, HohenheimMicrocopy.PROJECT.of("service_admin_only"));
        }
        // A switched-off service is no service any more yet keeps what it held: its removal finds it among the
        // accounts standing for no person that the project lists.
        List<SubjectTag> named = new ArrayList<>();
        for (Row account : Models.get(UserModel.class).find().noCache().where(UserModel.DISPLAY_NAME.eq(name))
                .and(UserModel.PERSON.eq(Boolean.FALSE)).all()) {
            SubjectTag tag = new SubjectTag(GrantSubjectType.USER, account.get(UserModel.ID));
            if (remove ? ProjectPeople.personOf(project, tag) != null : UserModel.actsAsService(account)) {
                named.add(tag);
            }
        }
        SubjectTag subject = named.size() == 1 ? named.getFirst() : null;
        ProjectPeople.Person listed = subject == null ? null : ProjectPeople.personOf(project, subject);
        if (remove) {
            if (listed == null) {
                throw Violations.ofField(SERVICE.getName(), name, HohenheimMicrocopy.PROJECT.of("service_not_in"));
            }
            told(project, name, true);
            ProjectPeople.remove(access, project, subject);
            return HohenheimMicrocopy.PROJECT.of("person_removed").withArg("name", name);
        }
        if (subject == null) {
            throw Violations.ofField(SERVICE.getName(), name, HohenheimMicrocopy.PROJECT.of("service_unknown"));
        }
        told(project, name, false);
        ProjectRoles.Role role = roleKept(input, listed);
        ProjectPeople.setService(access, project, subject.id(), role, picksKept(input, listed));
        return HohenheimMicrocopy.PROJECT.of("service_set").withArg("name", name).withArg("role", role.label());
    }

    /** @return the role the set names, else the one the listed person holds: a patch keeps what it does not name */
    private static ProjectRoles.@NonNull Role roleKept(@NonNull SetInput input,
                                                      ProjectPeople.@Nullable Person listed) {
        return input.role() == null && listed != null && listed.role() != null ? listed.role() : roleOf(input.role());
    }

    /** @return the rights the set picks, each choice it does not name kept as the listed person holds it */
    private static @NonNull List<ProjectRoles.Right> picksKept(@NonNull SetInput input,
                                                              ProjectPeople.@Nullable Person listed) {
        List<ProjectRoles.Right> held = listed == null ? List.of() : listed.picks();
        return picks(kept(input.console_power(), 0, held), kept(input.files(), 1, held),
            kept(input.backups(), 2, held), kept(input.config(), 3, held), kept(input.shell(), 4, held),
            kept(input.commands(), 5, held));
    }

    /** @return the service accounts a set may name, by their names: an administrator's alone, who alone gives one */
    private static @NonNull List<FieldOption<String>> serviceOptions(@NonNull AccessContext access) {
        if (!HohenheimAccess.isAdmin(access)) {
            return List.of();
        }
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row service : Accounts.services()) {
            String name = UserModel.personName(service);
            options.add(FieldOption.of(name, Microcopy.literal(name)));
        }
        return options;
    }

    /** Records on the project that the person was given a role in it, or taken out of it ({@code taken}). */
    private static void told(@NonNull Row project, @NonNull String person, boolean taken) {
        History.event(Models.get(ProjectModel.class), project.get(ProjectModel.ID),
            Change.fact(HohenheimActivityAction.PROJECT_PERSON_CHANGED, Map.of(HohenheimActivityAction.PERSON_KEY,
                person, HohenheimActivityAction.TAKEN_KEY, taken)));
    }

    /** @return the operator's People, listed on each project's page and never in the sidebar */
    public static @NonNull PanelResource<Membership> admin() {
        return entry(HohenheimIds.id("project_member"))
            .showInNav(false)
            .standsUnder(HohenheimSlugs.PROJECTS)
            .build();
    }

    /** @return the People of /manage: the Team cluster's, and at a project's address that project's, for its Managers */
    public static @NonNull PanelResource<Membership> manage() {
        return ManageTwin.listed(entry(ManageTwin.id("project_member")).navOrder(41),
                access -> !peopleProjects(access).isEmpty())
            .shownAtDoors()
            .build();
    }

    /** The feed the people lists hear: a project, a membership, a right or an invitation written. */
    private static final LiveFeed MEMBERS_FEED = LiveFeed.of(AccessContext::actsAsPerson, ProjectModel.MODEL_ID,
        GrantModel.MODEL_ID, RecordGrantModel.MODEL_ID, ProjectInvitationModel.MODEL_ID);

    /** The identity, parent, list, reads and operations both twins share. */
    private static PanelResource.@NonNull Builder<Membership> entry(@NonNull Identifier id) {
        return PanelResource.builder(id, HohenheimSlugs.PROJECT_MEMBERS, SUBJECT)
            .label(HohenheimMicrocopy.PROJECT.of("people"))
            .recordLabel(HohenheimMicrocopy.PROJECT.of("person"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.PROJECT_MEMBER)).icon(Icon.of("users"))
            .parent(ResourceParent.<Membership>of(HohenheimSlugs.PROJECTS, Membership::projectId)
                .tab(HohenheimSlugs.Tab.MEMBERS))
            .form(ResourceForm.<Membership>of(FormSpec.builder().add(MEMBER).add(PROJECT).add(ROLE).build()).build())
            // The person leads: his face, name and address (the row's title); the member field stays for search and
            // filters. At a project's address there is one project, so no project column or filter.
            .list(ResourceList.store(TableSpec.<Membership>builder()
                    .column(ColumnSpec.virtual(PERSON_COLUMN, HohenheimMicrocopy.PROJECT.of("person"))
                        .renderer(AuthTemplateIds.CMS_PERSON_CELL).build())
                    .column(ColumnSpec.fromField(MEMBER).hidden().build())
                    .column(ColumnSpec.virtual(ROLE_COLUMN, HohenheimMicrocopy.PROJECT.of("role"))
                        .absent(HohenheimMicrocopy.PROJECT.of("role_none")).build())
                    .column(ColumnSpec.virtual(MAY_COLUMN, HohenheimMicrocopy.PROJECT.of("may")).build())
                    .column(ColumnSpec.fromField(PROJECT).filterable()
                        .shownWhen(ProjectMembershipParts::awayFromAProjectsAddress).build())
                    .filter(FilterSpec.leaf(PROJECT, CoreTypes.CONTAINS)
                        .shownWhen(ProjectMembershipParts::awayFromAProjectsAddress).build())
                    .filter(FilterSpec.leaf(MEMBER, CoreTypes.CONTAINS).build())
                    .defaultSort(SortSpec.asc("project")).build(), PAGES,
                    (projectKey, applied, access) -> PAGES.inMemory(applied, memberships(access).stream()
                        .filter(row -> String.valueOf(row.projectId()).equals(String.valueOf(projectKey)))
                        .toList(), ProjectMembershipParts::cell, access), MEMBERS_FEED)
                .chrome(ListChrome.MINIMAL.withVerbInHeader(true).withRowActionKept(true))
                // At a project's address the list is that project's people, the reader among them (board FO135
                // People); elsewhere the resource's description stays the lead.
                .lead(ProjectMembershipParts::leadAtDoor)
                // A person's name opens his own page for a viewer this panel lets open it.
                .rowLink(ProjectMembershipParts::memberPage)
                .widgetsBelow(ProjectMembershipParts::rolesCard)
                .build())
            .reads(ResourceReads.<Membership>typed(Membership::key)
                .load((key, access) -> memberships(access).stream().filter(row -> row.key().equals(key))
                    .findFirst().orElse(null))
                // A page's row verbs ask their subjects at once: the request's one read of the people answers them.
                .loadMany((keys, access) -> memberships(access).stream().filter(row -> keys.contains(row.key()))
                    .toList())
                .values(ProjectMembershipParts::values).build()
                .title(membership -> Microcopy.literalOrNull(membership.member())))
            .actions(List.of(setAction(), changeAction(), removeAction()));
    }

    /**
     * Adding a person by his address: the set, never its removal (a listed person's Remove is the row's), and at a
     * project's address always that address's project.
     */
    private static @NonNull PanelAction<Membership> setAction() {
        return PanelAction.<Membership, Microcopy>places(SET, ActionPlacement.HEADER,
                (request, said) -> CmsActionResult.refreshWithToast(said))
            .fixed((none, request) -> {
                Map<String, @Nullable Object> fixed = new HashMap<>();
                fixed.put(REMOVE_ARGUMENT, false);
                // The project is never asked where it is given: at its address, and under the project the People tab
                // of its page is drawn on (the invoke route admitted it; the authorizer still judges it).
                if (GroupDoors.groupOf(Door.of(request.conduit())) != null) {
                    fixed.put(PROJECT_ARGUMENT, null);
                } else if (request.parent() != null && request.parent().record() instanceof Row project) {
                    fixed.put(PROJECT_ARGUMENT, String.valueOf((Object) project.get(ProjectModel.ID)));
                }
                return fixed;
            })
            .label(HohenheimMicrocopy.PROJECT.of("person_add"))
            .icon(Icon.of("user-plus"))
            .style(ActionStyle.PRIMARY)
            .inlineInHeader(true)
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PROJECT.of("person_add"))
                .confirmLabel(HohenheimMicrocopy.PROJECT.of("person_add_confirm"))
                .style(ActionStyle.PRIMARY).build())
            .build();
    }

    /**
     * Change is what a row performs (board FO135 People: the row opens it, the person's page waits in the menu): its
     * dialog is headed by the person it changes, opens with what he holds now and offers his removal in its footer,
     * which keeps its own confirmation and the last-Manager guard of its writer.
     */
    private static @NonNull PanelAction<Membership> changeAction() {
        return PanelAction.<Membership, String>places(CHANGE, ActionPlacement.ROW,
                (request, member) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.PROJECT.of("person_changed").withArg("name", member)))
            .label(HohenheimMicrocopy.PROJECT.of("person_change"))
            .icon(Icon.of("pen-to-square"))
            .inlineInRow(false)
            .rowDefault()
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PROJECT.of("person_change"))
                .confirmLabel(HohenheimMicrocopy.PROJECT.of("person_change_confirm")).build())
            // Named by the person until his face, name and address head the dialog.
            .dynamicConfirmation(member -> ConfirmationSpec.builder().title(Microcopy.literal(member.member()))
                .confirmLabel(HohenheimMicrocopy.PROJECT.of("person_change_confirm")).build())
            .inputHead((member, access) -> new RecordLead(member.person(), AuthTemplateIds.CMS_PERSON_CELL))
            .dialogAction(REMOVE.id())
            .inputValues((member, request) -> heldValues(member))
            .build();
    }

    /** @return the change form's values for what the person holds: his role, and each choice as he holds it */
    private static @NonNull Map<String, Object> heldValues(@NonNull Membership member) {
        Map<String, Object> values = new HashMap<>();
        if (member.role() != null) {
            values.put(ROLE_INPUT.getName(), member.role());
        }
        for (ProjectRoles.Choice choice : ProjectRoles.CHOICES) {
            ProjectRoles.Right held = null;
            for (ProjectRoles.Right option : choice.options()) {
                if (member.picks().contains(option.key())) {
                    held = option;
                }
            }
            values.put(choice.key(), choice.single() ? (Object) (held != null)
                : held == null ? NO_RIGHT : held.key());
        }
        return values;
    }

    private static @NonNull PanelAction<Membership> removeAction() {
        return PanelAction.<Membership, String>places(REMOVE, ActionPlacement.ROW,
                (request, member) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.PROJECT.of("person_removed").withArg("name", member)))
            .label(HohenheimMicrocopy.PROJECT.of("person_remove"))
            .dynamicLabel(member -> HohenheimMicrocopy.PROJECT.of("person_remove_from")
                .withArg("project", member.projectName()))
            .icon(Icon.of("xmark"))
            .style(ActionStyle.DESTRUCTIVE)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.PROJECT.of("person_remove"),
                HohenheimMicrocopy.PROJECT.of("person_remove_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** @return whether the reader is anywhere but at a project's own address, where there is one project */
    private static boolean awayFromAProjectsAddress(@NonNull AccessContext access) {
        return access.conduit() == null || GroupDoors.groupOf(Door.of(access.conduit())) == null;
    }

    /** @return the lead at a project's address, naming its project; null elsewhere, where the description leads */
    private static @Nullable Microcopy leadAtDoor(@NonNull AccessContext access) {
        Door door = access.conduit() == null ? null : Door.of(access.conduit());
        return door == null || GroupDoors.groupOf(door) == null || door.name() == null ? null
            : HohenheimMicrocopy.PROJECT.of("people_lead_at_door").withArg("project", door.name());
    }

    /**
     * "What a role may do", said once under the list: each role's name beside what it may, in the project's name at
     * its address.
     */
    private static @NonNull WidgetTree rolesCard(@NonNull ListScope scope) {
        AccessContext access = scope.accessContext();
        return rolesCard(access, projectWord(access));
    }

    /** @return the project a role's description names: the address's own at a project's address, else "the project" */
    private static @NonNull Microcopy projectWord(@NonNull AccessContext access) {
        Door door = access.conduit() == null ? null : Door.of(access.conduit());
        return door != null && GroupDoors.groupOf(door) != null && door.name() != null
            ? Microcopy.literal(door.name()) : HohenheimMicrocopy.PROJECT.of("role_the_project");
    }

    /** @return the roles card under the People tab of a project's operator page, in that project's name */
    private static @NonNull WidgetTree rolesCardOf(@NonNull Row project, @NonNull AccessContext access) {
        return rolesCard(access, Microcopy.literal(String.valueOf((Object) project.get(ProjectModel.NAME))));
    }

    /** @return "What a role may do", each role's description naming {@code project} */
    private static @NonNull WidgetTree rolesCard(@NonNull AccessContext access, @NonNull Microcopy project) {
        List<WidgetFact> facts = new ArrayList<>();
        for (ProjectRoles.Role role : ProjectRoles.ROLES) {
            facts.add(WidgetFact.of(access.text(role.label()),
                access.text(role.description().withArg("project", project))));
        }
        WidgetInstance card = new WidgetInstance(CardWidget.ID,
            Map.of("title", HohenheimMicrocopy.PROJECT.of("roles_may")),
            new WidgetTree(List.of(FactListWidget.of(facts))));
        return new WidgetTree(List.of(AdminDashboard.section(card)));
    }

    /** @return the membership's value of each declared field and of the person, role and rights columns */
    private static @NonNull Map<String, Object> values(@NonNull Membership row) {
        Map<String, Object> values = new HashMap<>();
        values.put(PROJECT.getName(), row.projectName());
        values.put(MEMBER.getName(), row.member());
        values.put(PERSON_COLUMN, row.person());
        values.put(ROLE.getName(), row.role());
        values.put(ROLE_COLUMN, row.role() == null ? null : roleOf(row.role()).label());
        values.put(MAY_COLUMN, row.may());
        return values;
    }

    private static @Nullable Object cell(@NonNull Membership row, @NonNull ColumnSpec column) {
        return values(row).get(column.name());
    }

    /**
     * The member's own page (a person's, a group's) for a viewer this panel lets open it.
     *
     * AIDEV-NOTE: a viewer who may not open it keeps the framework's fallback, the membership's own page: a row title
     * never loses its link (PanelRowLinks).
     */
    private static @Nullable RouteTarget memberPage(@NonNull Membership row, @NonNull PanelRequest request) {
        GrantSubjectType type = GrantSubjectType.fromStored(row.subjectType());
        // An invited person is his typed address alone until he accepts: no page of his account is linked.
        return type == null || row.invited() ? null
            : PartsReads.openRoute(request.panel(), type.modelId(), row.subjectId(), request.access());
    }

    /** @return the role choice: every registered role, by its key and label */
    private static @NonNull EnumField roleField(EnumField.@NonNull Builder role) {
        for (ProjectRoles.Role each : ProjectRoles.ROLES) {
            role.value(each.key(), each.label());
        }
        return role.build();
    }

    /**
     * @param describedBelow whether the chosen role's description (the roles card's words, {@link #rolesCard}) stands
     *                       under the choice in its help's place
     * @return the role as the board draws it: one choice of three, side by side
     */
    private static @NonNull FormEntry roleChoice(@NonNull EnumField role, boolean describedBelow) {
        Select.Builder<String> choice = Select.of(role).options(OptionSource.dynamic(context -> {
                List<FieldOption<String>> options = new ArrayList<>();
                for (ProjectRoles.Role each : ProjectRoles.ROLES) {
                    options.add(FieldOption.of(each.key(), each.label()).withDescription(
                        each.description().withArg("project", projectWord(context.accessContext()))));
                }
                return options;
            }))
            .presentation(Select.Presentation.SEGMENTS);
        return (describedBelow ? choice.describesChoiceBelow() : choice).build();
    }

    /**
     * Adds a Helper's choices, each shown only while the role is Helper: a single right as a tick, a choice among
     * several (Files) as one pick of them or none.
     */
    private static FormSpec.@NonNull Builder withRights(FormSpec.@NonNull Builder form) {
        for (ProjectRoles.Choice choice : ProjectRoles.CHOICES) {
            if (choice.single()) {
                form.add(BooleanField.builder(choice.key()).label(choice.label()).help(choice.description()).build());
            } else {
                EnumField.Builder options = EnumField.builder(choice.key()).label(choice.label())
                    .help(choice.description()).defaultValue(NO_RIGHT)
                    .value(NO_RIGHT, HohenheimMicrocopy.PROJECT.of("right_none_option"));
                for (ProjectRoles.Right option : choice.options()) {
                    options.value(option.key(), option.option());
                }
                EnumField field = options.build();
                form.add(Select.of(field).options(FieldFormEntryDefaults.enumOptionSource(field))
                    .presentation(Select.Presentation.SEGMENTS).build());
            }
            // Running commands is given beside any role; every other choice is a Helper's.
            if (!ProjectRoles.COMMANDS.key().equals(choice.key())) {
                form.showWhen(choice.key(), ROLE_INPUT.getName(), ProjectRoles.HELPER.key());
            }
        }
        return form;
    }

    private static @Nullable Boolean picked(OperationInput.@NonNull Values values, @NonNull String key) {
        return values.coerced().get(key) instanceof Boolean picked ? picked : null;
    }

    private static @Nullable String chosen(OperationInput.@NonNull Values values, @NonNull String key) {
        return values.coerced().get(key) instanceof String chosen ? chosen : null;
    }

    /**
     * @param answer the call's answer to the choice at {@code index} of {@link ProjectRoles#CHOICES}, null when it
     *               names none
     * @param held   the rights the person holds now
     * @return the answer, else what the person holds of that choice now: a tick, or the key of the option held, else
     *         {@link #NO_RIGHT}
     */
    private static @NonNull Object kept(@Nullable Object answer, int index, @NonNull List<ProjectRoles.Right> held) {
        if (answer != null) {
            return answer;
        }
        ProjectRoles.Choice choice = ProjectRoles.CHOICES.get(index);
        for (ProjectRoles.Right option : choice.options()) {
            if (held.contains(option)) return choice.single() ? Boolean.TRUE : option.key();
        }
        return choice.single() ? Boolean.FALSE : NO_RIGHT;
    }

    /**
     * @param answers each choice's answer in {@link ProjectRoles#CHOICES}' order: a tick for a single right, the key
     *                of the picked option for a choice among several
     * @return the picks made, in {@link ProjectRoles#RIGHTS}' order
     */
    private static @NonNull List<ProjectRoles.Right> picks(@Nullable Object... answers) {
        List<ProjectRoles.Right> picks = new ArrayList<>();
        for (int i = 0; i < answers.length && i < ProjectRoles.CHOICES.size(); i++) {
            for (ProjectRoles.Right option : ProjectRoles.CHOICES.get(i).options()) {
                boolean single = ProjectRoles.CHOICES.get(i).single();
                if (single ? Boolean.TRUE.equals(answers[i]) : option.key().equals(answers[i])) {
                    picks.add(option);
                }
            }
        }
        return picks;
    }

    /** @throws Violations when the token names no role */
    private static ProjectRoles.@NonNull Role roleOf(@Nullable String token) {
        ProjectRoles.Role role = ProjectRoles.byKey(token);
        if (role == null) {
            throw Violations.ofField(ROLE_INPUT.getName(), token, HohenheimMicrocopy.PROJECT.of("role_unknown"));
        }
        return role;
    }

    /** @return the project a submit names by its id, or at a project's address that address's project; null for none */
    private static @Nullable Row projectOf(@Nullable String projectKey, @NonNull AccessContext access) {
        if (projectKey != null && !projectKey.isBlank()) {
            Integer projectId = parseOrNull(projectKey.strip());
            return projectId == null ? null : Models.get(ProjectModel.class).findById(projectId);
        }
        UUID group = GroupDoors.groupOf(Door.of(access.conduit()));
        return group == null ? null : Projects.projectForGroup(group);
    }

    /** @return the projects a set may name: the ones whose people the reader manages, by id and name */
    private static @NonNull List<FieldOption<String>> projectOptions(@NonNull AccessContext access) {
        return Projects.optionsOf(ProjectPeople.peopleManagedAmong(access, peopleProjects(access)),
            id -> String.valueOf((Object) id));
    }

    /**
     * A project's people as its read says them, one line each ("person: Ada, Helper (Console and power)"), for a
     * reader who manages its people; another reader is told nothing of them.
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        for (Membership person : memberships(access)) {
            String project = String.valueOf(person.projectId());
            if (!keys.contains(project)) {
                continue;
            }
            Microcopy role = person.role() == null ? HohenheimMicrocopy.PROJECT.of("role_none")
                : roleOf(person.role()).label();
            // An account standing for no person in a project is a service account (a switched-off one too): said as
            // one, never read as a person.
            Microcopy who = person.person().noPerson()
                ? HohenheimMicrocopy.PROJECT.of("service_named").withArg("name", person.member())
                : Microcopy.literal(person.member());
            Microcopy said = person.may() == null
                ? HohenheimMicrocopy.PROJECT.of("person_line").withArg("name", who).withArg("role", role)
                : HohenheimMicrocopy.PROJECT.of("person_line_may").withArg("name", who)
                    .withArg("role", role).withArg("may", person.may());
            lines.computeIfAbsent(project, ignored -> new ArrayList<>())
                .add(new RecordReadLines.Line("person", access.text(said)));
        }
        return lines;
    }

    private static @Nullable DomainRefusal managesPeopleOf(@NonNull Membership person, @Nullable Object input,
                                                           @NonNull AccessContext access) {
        // The group the listed person was read with: a row's verbs are judged without reading its project again.
        return ProjectPeople.mayManagePeople(access, person.groupId()) ? null
            : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no person of a project whose people the caller manages");
    }

    private static @NonNull Row projectRow(@NonNull Membership person) {
        return Objects.requireNonNull(Models.get(ProjectModel.class).findById(person.projectId()),
            "an authorized person's project exists");
    }

    private static @NonNull SubjectTag tagOf(@NonNull Membership person) {
        return new SubjectTag(Objects.requireNonNull(GrantSubjectType.fromStored(person.subjectType()),
            "a listed person's type is known"), person.subjectId());
    }

    /**
     * The people the subject keys name, whoever asks (the authorizer judges the caller): each project's people read
     * once per request, the list's own read included.
     *
     * @param access the caller, null outside a request (nothing is kept)
     */
    private static @NonNull Map<String, Membership> loadAll(@NonNull List<String> keys,
                                                            @Nullable AccessContext access) {
        Map<Integer, List<Membership>> read = kept(access);
        Set<Integer> unread = new LinkedHashSet<>();
        for (String key : keys) {
            int colon = key.indexOf(':');
            Integer projectId = colon < 1 ? null : parseOrNull(key.substring(0, colon));
            if (projectId != null && !read.containsKey(projectId)) {
                unread.add(projectId);
            }
        }
        if (!unread.isEmpty()) {
            keep(read, Models.get(ProjectModel.class).find().where(ProjectModel.ID.in(unread)).all(), unread);
        }
        Map<String, Membership> found = new LinkedHashMap<>();
        for (List<Membership> people : read.values()) {
            for (Membership person : people) {
                if (keys.contains(person.key())) {
                    found.put(person.key(), person);
                }
            }
        }
        return found;
    }

    /** @return the request's kept people per project, a fresh map outside a request */
    private static @NonNull Map<Integer, List<Membership>> kept(@Nullable AccessContext access) {
        Conduit conduit = access == null ? null : access.conduit();
        return conduit == null ? new HashMap<>() : conduit.memo(READ_PEOPLE, ConcurrentHashMap::new);
    }

    /** Reads the projects' people into the kept map, a project with none kept as none. */
    private static void keep(@NonNull Map<Integer, List<Membership>> read, @NonNull List<Row> projects,
                             @NonNull Collection<Integer> asked) {
        Map<Integer, List<Membership>> byProject = new HashMap<>();
        for (Integer projectId : asked) {
            byProject.put(projectId, new ArrayList<>());
        }
        for (Membership person : rows(projects)) {
            byProject.computeIfAbsent(person.projectId(), ignored -> new ArrayList<>()).add(person);
        }
        read.putAll(byProject);
    }

    private static @Nullable Integer parseOrNull(@NonNull String text) {
        return text.chars().allMatch(Character::isDigit) && !text.isEmpty() ? Integer.valueOf(text) : null;
    }

    /** The projects whose people the reader reads, as this request read them. */
    private static final IdentifierKey<List<Row>> READABLE = IdentifierKey.of("hohenheim", "project_people_readable");

    /**
     * @return the projects whose people the reader may read (ProjectPeople.peopleReadableAmong), among the ones it
     *         sees; read once per request
     */
    static @NonNull List<Row> peopleProjects(@NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        return conduit == null ? ProjectPeople.peopleReadableAmong(access, Projects.visibleTo(access))
            : conduit.memo(READABLE, () -> ProjectPeople.peopleReadableAmong(access, Projects.visibleTo(access)));
    }

    /**
     * Every person of the projects whose people the reader reads: a fixed number of reads (the projects, their
     * groups, their memberships, their rights, the people's labels) once per request, whatever the number of projects
     * and people and however many parts of the page ask.
     */
    static List<Membership> memberships(AccessContext access) {
        List<Row> projects = peopleProjects(access);
        Map<Integer, List<Membership>> read = kept(access);
        List<Row> unread = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        for (Row project : projects) {
            Integer id = project.get(ProjectModel.ID);
            ids.add(id);
            if (!read.containsKey(id)) {
                unread.add(project);
            }
        }
        if (!unread.isEmpty()) {
            List<Integer> asked = new ArrayList<>();
            for (Row project : unread) {
                asked.add(project.get(ProjectModel.ID));
            }
            keep(read, unread, asked);
        }
        List<Membership> rows = new ArrayList<>();
        for (Integer id : ids) {
            rows.addAll(read.getOrDefault(id, List.of()));
        }
        return rows;
    }

    private static @NonNull List<Membership> rows(@NonNull List<Row> projects) {
        List<List<ProjectPeople.Person>> people = ProjectPeople.peopleOf(projects);
        List<String> subjects = new ArrayList<>();
        Set<UUID> accounts = new LinkedHashSet<>();
        for (List<ProjectPeople.Person> persons : people) {
            for (ProjectPeople.Person person : persons) {
                // An invited person is shown by the address typed alone: nothing of his account is read.
                if (person.invited()) {
                    continue;
                }
                subjects.add(person.subject().token());
                if (person.subject().type() == GrantSubjectType.USER) {
                    accounts.add(person.subject().id());
                }
            }
        }
        Map<String, String> labels = HohenheimAccess.subjectLabels(subjects);
        // The people's faces, names and addresses: one read of their accounts, whatever their number.
        Map<UUID, Row> users = new HashMap<>();
        if (!accounts.isEmpty()) {
            for (Row user : Models.get(UserModel.class).find().where(UserModel.ID.in(accounts)).all()) {
                users.put(user.get(UserModel.ID), user);
            }
        }
        List<Membership> rows = new ArrayList<>();
        for (int i = 0; i < projects.size(); i++) {
            Row project = projects.get(i);
            String name = String.valueOf((Object) project.get(ProjectModel.NAME));
            for (ProjectPeople.Person person : people.get(i)) {
                String subject = person.subject().token();
                List<Microcopy> may = new ArrayList<>();
                for (ProjectRoles.Right pick : person.picks()) {
                    may.add(pick.label());
                }
                // A member of before roles holds the project as he always did; a set no role recognises, nothing; a
                // role of fixed rights says them in its own word, never a blank cell; an invited person nothing yet.
                Microcopy says = person.invited() ? HohenheimMicrocopy.PROJECT.of("may_invited")
                    : person.whole() ? HohenheimMicrocopy.PROJECT.of("may_whole")
                    : person.role() == null ? HohenheimMicrocopy.PROJECT.of("may_nothing")
                    : person.role().picksRights() ? Microcopy.list(may, ListStyle.UNITS)
                    : may.isEmpty() ? person.role().may()
                    : HohenheimMicrocopy.PROJECT.of("reach_with_commands").withArg("role", person.role().may());
                String label = person.invited() ? Objects.requireNonNull(person.invitedAs())
                    : String.valueOf(labels.getOrDefault(subject, subject));
                Row user = person.invited() ? null : users.get(person.subject().id());
                AuthPersonCell face = user != null && person.subject().type() == GrantSubjectType.USER
                    ? AuthAdminParts.personCell(user) : new AuthPersonCell(label, "", "", false, false, false, null);
                rows.add(new Membership(person.projectId() + ":" + subject, person.projectId(), person.groupId(), name,
                    person.subject().type().key(), person.subject().id(), label, face,
                    person.role() == null ? null : person.role().key(), says,
                    person.picks().stream().map(ProjectRoles.Right::key).toList(), person.invited()));
            }
        }
        return rows;
    }
}
