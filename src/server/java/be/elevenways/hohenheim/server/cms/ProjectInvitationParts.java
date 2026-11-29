package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.ProjectInvitationModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.SubjectReadPath;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The invitations a person holds into projects, in /manage: each project by its name with the role he is invited to,
 * and Join and Decline on its row, which ProjectPeople answers; shown only while he holds one.
 *
 * AIDEV-NOTE: a reader sees his own invitations and nobody else's (ProjectPeople.invitationsHeldBy reads his account),
 * so the list is never a probe. The verbs are the person's own word and kept from assistants. Project names are
 * verbatim; headings and roles are localized.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectInvitationParts {

    /**
     * One invitation the reader holds.
     *
     * @param key the project's id
     */
    public record Invitation(@NonNull String key, @NonNull String projectName, @NonNull Microcopy role) {}

    private static final StringField PROJECT = StringField.builder("project")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project")).build();
    private static final String ROLE_COLUMN = "role_word";


    /** The invitation of one project the reader holds, by the project's id. */
    static final SubjectType<Invitation> SUBJECT = SubjectType.of(HohenheimIds.id("project_invitation_held"),
        Invitation.class, Invitation::key);

    /** The read of a verb's subject: the reader's own invitations, read once per request. */
    private static final SubjectReadPath<Invitation> READ = SubjectReadPath.of(
        HohenheimIds.id("project_invitation_read"), SUBJECT, access -> true, ProjectInvitationParts::loadAll);

    /** Joins the project with the role the invitation names. */
    public static final Operation<Invitation, Void, Microcopy> ACCEPT = Operation.declare(
            HohenheimIds.id("project_invitation_accept"))
        .happened(OperationSentences.of("project_invitation_accept"))
        .label(HohenheimMicrocopy.PROJECT.of("invitation_accept"))
        .icon(Icon.of("check"))
        .one(SUBJECT)
        .notForAssistants(KeptFromAssistants.PROJECT_INVITATION)
        .gate(OperationGate.interactiveAccount())
        .result(Microcopy.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Declines the invitation: it goes, nothing else. */
    public static final Operation<Invitation, Void, Microcopy> DECLINE = Operation.declare(
            HohenheimIds.id("project_invitation_decline"))
        .happened(OperationSentences.of("project_invitation_decline"))
        .label(HohenheimMicrocopy.PROJECT.of("invitation_decline"))
        .icon(Icon.of("xmark"))
        .one(SUBJECT)
        .notForAssistants(KeptFromAssistants.PROJECT_INVITATION)
        .gate(OperationGate.interactiveAccount())
        .result(Microcopy.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** The feed the list hears: an invitation written, accepted or declined. */
    private static final LiveFeed FEED = LiveFeed.of(AccessContext::actsAsPerson, ProjectInvitationModel.MODEL_ID);

    static {
        OperationHandlers.loader(SUBJECT, key -> loadAll(List.of(key), null).get(key));
        OperationHandlers.attach(ACCEPT)
            .readPath(READ)
            .authorize(ProjectInvitationParts::holds)
            .handle(call -> {
                Invitation invitation = call.subject();
                ProjectPeople.accept(Objects.requireNonNull(call.access(), "an answer has its caller"),
                    projectRow(invitation));
                return HohenheimMicrocopy.PROJECT.of("invitation_accepted")
                    .withArg("project", invitation.projectName()).withArg("role", invitation.role());
            });
        OperationHandlers.attach(DECLINE)
            .readPath(READ)
            .authorize(ProjectInvitationParts::holds)
            .handle(call -> {
                Invitation invitation = call.subject();
                ProjectPeople.decline(Objects.requireNonNull(call.access(), "an answer has its caller"),
                    projectRow(invitation));
                return HohenheimMicrocopy.PROJECT.of("invitation_declined")
                    .withArg("project", invitation.projectName());
            });
    }

    private ProjectInvitationParts() {}

    /** @return the reader's Invitations in /manage, in its sidebar while he holds one */
    public static @NonNull PanelResource<Invitation> manage() {
        TableSpec<Invitation> table = TableSpec.<Invitation>builder()
            .column(ColumnSpec.fromField(PROJECT).build())
            .column(ColumnSpec.virtual(ROLE_COLUMN, HohenheimMicrocopy.PROJECT.of("role")).build())
            .inlineRowActions(2)
            .build();
        return ManageTwin.listed(PanelResource.builder(ManageTwin.id("project_invitation"),
                    HohenheimSlugs.PROJECT_INVITATIONS, SUBJECT)
                .label(HohenheimMicrocopy.PROJECT.of("invitations"))
                .recordLabel(HohenheimMicrocopy.PROJECT.of("invitation"))
                .description(HohenheimMicrocopy.PROJECT.of("invitations_hint"))
                .icon(Icon.of("envelope-open"))
                .navOrder(42)
                .list(ResourceList.store(table, StorePages.inMemory(table, ProjectInvitationParts::invitations,
                        ProjectInvitationParts::cell), FEED)
                    .chrome(ListChrome.MINIMAL.withRowActionKept(true))
                    .build())
                .reads(ResourceReads.<Invitation>typed(Invitation::key)
                    .load((key, access) -> loadAll(List.of(key), access).get(key))
                    .values(ProjectInvitationParts::values).build()
                    .title(invitation -> Microcopy.literalOrNull(invitation.projectName())))
                .actions(List.of(answer(ACCEPT, ActionStyle.PRIMARY), answer(DECLINE, ActionStyle.DEFAULT))),
                access -> !ProjectPeople.invitationsHeldBy(access).isEmpty())
            .build();
    }

    private static @NonNull PanelAction<Invitation> answer(@NonNull Operation<Invitation, Void, Microcopy> verb,
                                                           @NonNull ActionStyle style) {
        return PanelAction.<Invitation, Microcopy>places(verb, ActionPlacement.ROW,
                (request, answered) -> CmsActionResult.refreshWithToast(answered))
            .label(verb.label())
            .style(style)
            .build();
    }

    /** @return the reader's own invitations, each project read once */
    private static @NonNull List<Invitation> invitations(@NonNull AccessContext access) {
        List<Row> held = ProjectPeople.invitationsHeldBy(access);
        List<Integer> projectIds = new ArrayList<>();
        for (Row invitation : held) {
            projectIds.add(invitation.get(ProjectInvitationModel.PROJECT_ID));
        }
        Map<Integer, Row> projects = new HashMap<>();
        if (!projectIds.isEmpty()) {
            for (Row project : Models.get(ProjectModel.class).find().where(ProjectModel.ID.in(projectIds)).all()) {
                projects.put(project.get(ProjectModel.ID), project);
            }
        }
        List<Invitation> invitations = new ArrayList<>();
        for (Row invitation : held) {
            Row project = projects.get((Integer) invitation.get(ProjectInvitationModel.PROJECT_ID));
            ProjectRoles.Role role = ProjectRoles.byKey(invitation.get(ProjectInvitationModel.ROLE));
            if (project != null && role != null) {
                invitations.add(new Invitation(String.valueOf((Object) project.get(ProjectModel.ID)),
                    String.valueOf((Object) project.get(ProjectModel.NAME)), role.label()));
            }
        }
        return invitations;
    }

    /** @param access the reader, null outside a request (who holds nothing then) */
    private static @NonNull Map<String, Invitation> loadAll(@NonNull List<String> keys,
                                                            @Nullable AccessContext access) {
        Map<String, Invitation> found = new LinkedHashMap<>();
        if (access == null) {
            return found;
        }
        for (Invitation invitation : invitations(access)) {
            if (keys.contains(invitation.key())) {
                found.put(invitation.key(), invitation);
            }
        }
        return found;
    }

    private static @Nullable DomainRefusal holds(@NonNull Invitation invitation, @Nullable Object input,
                                                 @NonNull AccessContext access) {
        return loadAll(List.of(invitation.key()), access).containsKey(invitation.key()) ? null
            : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no invitation of this project the caller holds");
    }

    private static @NonNull Row projectRow(@NonNull Invitation invitation) {
        return Objects.requireNonNull(Models.get(ProjectModel.class).findById(Integer.valueOf(invitation.key())),
            "an authorized invitation's project exists");
    }

    private static @NonNull Map<String, Object> values(@NonNull Invitation invitation) {
        Map<String, Object> values = new HashMap<>();
        values.put(PROJECT.getName(), invitation.projectName());
        values.put(ROLE_COLUMN, invitation.role());
        return values;
    }

    private static @Nullable Object cell(@NonNull Invitation invitation, @NonNull ColumnSpec column) {
        return values(invitation).get(column.name());
    }
}
