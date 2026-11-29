package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.HohenheimFlash;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.server.cms.TenantScopes;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.Nested;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.SiblingSubject;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.body.FormSubmissionRawValues;
import be.elevenways.zenit.server.operation.InputScope;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.peer.KeptRecords;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Handlers for the template endpoints beside the zenit-cms panel (the checksummed export download, the paste import)
 * and the server half of the template operations: create from template, approve and unapprove.
 *
 * AIDEV-NOTE: no authorizer asks create authority: the shared funnel refuses a caller without it by name (as the
 * submit always did), and the placements hide their affordance on the same question. The create's input scope is
 * resolved per admitted template and caller: the template's own variable form, the host pick only for an operator and
 * the projects the caller may create into; a blank secret falls back to its declared default as a server-only default,
 * so it validates without ever being rendered (O04).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceTemplateHandlers {

    /**
     * Background installs run here; the durable install_state is the progress record. A runtime member, so the
     * runtime's stop interrupts an install still running and waits for it before the datasource closes.
     */
    private static final JobRunnerGroup.Member INSTALL_RUNNER =
        RuntimeJobs.GROUP.member("hh-template-install", JobRunnerGroup.StopMode.CANCEL);

    /** The templates a caller may create from: every operation over one selected template reads through it. */
    private static final RecordSource<InstanceTemplateModel> SELECTABLE_TEMPLATES =
            RecordSource.of(InstanceTemplateModel.REF)
        .id(HohenheimIds.id("selectable_template"))
        .project(InstanceTemplateModel.NAME, InstanceTemplateModel.KIND)
        .scopedBy(TenantScopes.INSTANCE_TEMPLATES).build();

    static {
        OperationHandlers.attach(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE)
            .source(SELECTABLE_TEMPLATES)
            .inputScopeKeepingHeld(InstanceTemplateHandlers::inputScope, InstanceTemplateHandlers::heldScope)
            .handle(InstanceTemplateHandlers::createFromTemplate);
        OperationHandlers.attach(InstanceTemplateOperations.APPROVE_TEMPLATE)
            .applies(template -> template.get(InstanceTemplateModel.APPROVED_AT) == null)
            .handle(InstanceTemplateHandlers::approve);
        OperationHandlers.attach(InstanceTemplateOperations.UNAPPROVE_TEMPLATE)
            .applies(template -> template.get(InstanceTemplateModel.APPROVED_AT) != null)
            .handle(InstanceTemplateHandlers::unapprove);
    }

    private InstanceTemplateHandlers() {
    }

    /** @return the source an operation over one selected template reads its subject through */
    public static @NonNull RecordSource<InstanceTemplateModel> selectableTemplates() {
        return SELECTABLE_TEMPLATES;
    }

    /** Forces the class to load, so the operation's handler is attached before boot verifies it. */
    public static void init() {
        HohenheimEndpoints.INSTANCE_TEMPLATES_EXPORT.setHandler(conduit -> {
            Integer templateId = conduit.getParameter(HohenheimEndpoints.TEMPLATE_ID);
            Row template = Models.get(InstanceTemplateModel.class).findById(templateId);
            if (template == null) {
                return HandlerSupport.redirect(
                    CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES));
            }
            String document = new TemplatePortability().export(template);
            String name = String.valueOf((Object) template.get(InstanceTemplateModel.NAME));
            HandlerSupport.download(conduit, "application/json", name + ".template.json",
                document.getBytes(StandardCharsets.UTF_8));
            return null;
        });

        HohenheimEndpoints.INSTANCE_TEMPLATES_IMPORT.setHandler(conduit -> {
            Map<String, Object> form = FormSubmissionRawValues.fromConduit(conduit);
            String catalogApp = HandlerSupport.submittedString(form, TemplateDocuments.CATALOG_APP);
            String document = HandlerSupport.submittedString(form, TemplateDocuments.DOCUMENT);
            if (catalogApp.isEmpty() && document.isEmpty()) {
                return importError(conduit, "document_required");
            }
            try {
                int templateId = TemplateDocuments.imported(catalogApp, document,
                    HandlerSupport.submittedString(form, TemplateDocuments.SOURCE));
                return HandlerSupport.redirect(
                    CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES, templateId));
            } catch (Violations violations) {
                return importErrorText(conduit, HandlerSupport.violationMessage(violations));
            }
        });
    }

    // -- approval: the operator act that makes a template tenant-selectable ------------------------------------

    /**
     * Stamps who approved the template and when, after the approval-time lane of the vocabulary gate: a
     * function-library script calling helpers the shim lacks must not become tenant-selectable, refused BY NAME before
     * the stamp.
     */
    private static @Nullable Void approve(@NonNull OperationCall<Row, Void> call) {
        Row template = call.subject();
        CommunityScripts.requireVocabularyImplemented(template.get(InstanceTemplateModel.INSTALL_SCRIPT),
            "install script");
        CommunityScripts.requireVocabularyImplemented(template.get(InstanceTemplateModel.UPDATE_SCRIPT),
            "update script");
        template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        template.set(InstanceTemplateModel.APPROVED_BY_USER_ID,
            Objects.requireNonNull(call.access(), "an operator approves").accountId());
        Models.get(InstanceTemplateModel.class).save(template, Change.fact(HohenheimActivityAction.APPROVED));
        return null;
    }

    private static @Nullable Void unapprove(@NonNull OperationCall<Row, Void> call) {
        Row template = call.subject();
        template.set(InstanceTemplateModel.APPROVED_AT, null);
        template.set(InstanceTemplateModel.APPROVED_BY_USER_ID, null);
        Models.get(InstanceTemplateModel.class).save(template, Change.fact(HohenheimActivityAction.UNAPPROVED));
        return null;
    }

    // -- the create-from-template operation ---------------------------------------------------------------------

    /**
     * The input one admitted template asks of this caller: its variable form, the host pick for an operator alone and
     * the projects the caller may create into, each replacing the declared entry of the same name. Each host is judged
     * for the template's kind and settings, charged to the owner the create would charge (the chosen project's, else
     * the caller's), through the verdict the create's own placement refuses by.
     *
     * AIDEV-NOTE: shared with "Put something online", whose input declares these entries under the same names; any
     * other entry of {@code declared} is kept as it is.
     */
    public static @NonNull InputScope inputScope(@Nullable Row template, @NonNull FormSpec declared,
                                                 @Nullable AccessContext access) {
        if (template == null) {
            return InputScope.of(declared);
        }
        int templateId = template.get(InstanceTemplateModel.ID);
        InstanceTemplates templates = new InstanceTemplates();
        Map<String, FormEntry> replaced = new LinkedHashMap<>();
        replaced.put(InstanceTemplateOperations.VARIABLES, Nested.of(InstanceTemplateOperations.VARIABLES)
            .subSpec(templates.variableFormSpec(templateId)).answeredAsPairs().build());
        replaced.put(InstanceTemplateOperations.HOST_ID.getName(), Select.of(InstanceTemplateOperations.HOST_ID)
            .options(OptionSource.of(access != null && HohenheimAccess.isAdmin(access) ? hostOptions() : List.of()))
            .judgedBySiblings(List.of(InstanceTemplateOperations.PROJECT_ID.getName(),
                    InstanceTemplateOperations.ENVIRONMENT_ID.getName()), new SiblingSubject<HostSubject>() {
                    @Override
                    public @Nullable HostSubject subjectOf(@NonNull EditContext context,
                                                           @NonNull Map<String, String> siblings) {
                        return subjectOf(context, siblings, Map.of());
                    }

                    // A submit prices the memory its memory question was answered with, beside the host it picks.
                    @Override
                    public @Nullable HostSubject subjectOf(@NonNull EditContext context,
                                                           @NonNull Map<String, String> siblings,
                                                           @NonNull Map<String, ?> scopeValues) {
                        String bucket = InstanceQuota.creationBucketInto(
                            siblings.get(InstanceTemplateOperations.PROJECT_ID.getName()),
                            siblings.get(InstanceTemplateOperations.ENVIRONMENT_ID.getName()),
                            context.accessContext());
                        return bucket == null ? null : new HostSubject(bucket, templates.answeredMemory(templateId,
                            scopeValues.get(InstanceTemplateOperations.VARIABLES)));
                    }
                },
                (context, subject, serverId) -> InstanceTemplates.hostRefusal(template, serverId, subject.bucket(),
                    subject.memoryMb()))
            .build());
        replaced.put(InstanceTemplateOperations.PROJECT_ID.getName(), Select.of(InstanceTemplateOperations.PROJECT_ID)
            .options(OptionSource.of(access == null ? List.of() : projects(access))).build());
        Map<String, Object> secrets = templates.secretDefaults(templateId);
        return InputScope.of(replacing(declared, replaced)).withServerDefaults(secrets.isEmpty() ? Map.of()
            : Map.of(InstanceTemplateOperations.VARIABLES, secrets));
    }

    /**
     * What a host pick of a create is judged by: the owner it charges and the memory its memory question asks.
     *
     * @param memoryMb the answered memory, null for a template asking none or a question left blank
     */
    private record HostSubject(@NonNull String bucket, @Nullable Integer memoryMb) {
    }

    /**
     * The input a linked server's template asks, drawn from what this server keeps of that server alone: the
     * template's variables, its hosts (named only: no fact of this server is read under another server's id) and its
     * projects. No server default: a blank secret falls back to its default on the template's own server, which
     * resolves its own scope again and judges every posted value.
     *
     * AIDEV-NOTE: what that server would show the person: it shows an administrator every host and every project
     * ({@link Projects#visibleTo}), and only an administrator of this server is carried there (ClusterCalls), speaking
     * there with this server's word, which holds the administrator's permission. Anyone else is offered no host and no
     * project here: a project's members are grants of that server, which no shared kind carries (fail closed).
     */
    public static @NonNull InputScope heldScope(@NonNull KeptRecords kept, @Nullable KeptRow template,
                                                @NonNull FormSpec declared, @Nullable AccessContext access) {
        if (template == null) {
            return InputScope.of(declared);
        }
        List<Row> variables = new ArrayList<>();
        for (KeptRow variable : kept.of(Models.get(InstanceTemplateVariableModel.class))) {
            Object owner = variable.get(InstanceTemplateVariableModel.TEMPLATE_ID);
            if (template.key().equals(String.valueOf(owner))) {
                variables.add(variable);
            }
        }
        variables.sort(Comparator.comparing(variable -> String.valueOf(
            (Object) variable.get(InstanceTemplateVariableModel.KEY))));
        boolean administrator = access != null && HohenheimAccess.isAdmin(access);
        List<FieldOption<Integer>> hosts = new ArrayList<>();
        List<FieldOption<Integer>> projects = new ArrayList<>();
        if (administrator) {
            for (KeptRow host : kept.of(Models.get(HostModel.class))) {
                hosts.add(HostParts.heldHostOption(host));
            }
            projects.addAll(Projects.optionsOf(kept.of(Models.get(ProjectModel.class)), id -> id));
        }
        Map<String, FormEntry> replaced = new LinkedHashMap<>();
        replaced.put(InstanceTemplateOperations.VARIABLES, Nested.of(InstanceTemplateOperations.VARIABLES)
            .subSpec(new InstanceTemplates().variableFormSpec(variables)).build());
        replaced.put(InstanceTemplateOperations.HOST_ID.getName(), Select.of(InstanceTemplateOperations.HOST_ID)
            .options(OptionSource.of(hosts)).build());
        replaced.put(InstanceTemplateOperations.PROJECT_ID.getName(), Select.of(InstanceTemplateOperations.PROJECT_ID)
            .options(OptionSource.of(projects)).build());
        return InputScope.of(replacing(declared, replaced));
    }

    /**
     * @return {@code declared} with each entry named in {@code replaced} swapped for its replacement, its sections and
     *         steps kept (a replacement keeps its entry's name); its tabs, groups and conditions are not carried, so
     *         only a form declaring none is replaced
     */
    public static @NonNull FormSpec replacing(@NonNull FormSpec declared, @NonNull Map<String, FormEntry> replaced) {
        return replacing(declared, replaced, UnaryOperator.identity());
    }

    /** {@link #replacing(FormSpec, Map)} with each step as {@code steps} words it. */
    public static @NonNull FormSpec replacing(@NonNull FormSpec declared, @NonNull Map<String, FormEntry> replaced,
                                              @NonNull UnaryOperator<FormStep> steps) {
        FormSpec.Builder form = FormSpec.builder();
        for (FormEntry entry : declared.entries()) {
            form.add(replaced.getOrDefault(entry.name(), entry));
        }
        declared.sections().forEach(form::section);
        declared.declaredSteps().forEach(step -> form.step(steps.apply(step)));
        return form.build();
    }

    /**
     * THE accepted-create consumer: the shared funnel, then the template's install step in the background.
     *
     * AIDEV-NOTE: SYSTEM authority for the install: the create was the gate, and the install stamps pipeline-owned
     * columns no tenant write may author. It stays the creator's action (runAsSystem keeps the caller's attribution).
     * The durable install_state (pending, installing, installed or failed) IS the progress record.
     */
    private static @NonNull Integer createFromTemplate(
            @NonNull OperationCall<Row, InstanceTemplateOperations.CreateFromTemplate> call) {
        Row template = call.subject();
        int instanceId = new InstanceTemplates().createFromTemplate(template, Objects.requireNonNull(call.input()),
            call.access());
        if (InstanceTemplates.hasInstallStep(template)) {
            INSTALL_RUNNER.get().fireAndForget(() -> ExecutionIdentity.runAsSystem(
                HohenheimSystemPurposes.TEMPLATE_INSTALL, () -> {
                try {
                    new InstanceInstalls().install(instanceId);
                } catch (RuntimeException error) {
                    Blast.log("INSTANCE: background install for", instanceId, "failed:", error.getMessage());
                }
            }));
        }
        return instanceId;
    }

    /**
     * @return every host as an option, for an operator's host pick (placement still judges the choice), each with the
     *         Hosts list's facts ({@link HostParts#hostOption})
     */
    public static @NonNull List<FieldOption<Integer>> hostOptions() {
        List<FieldOption<Integer>> options = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            options.add(HostParts.hostOption(server));
        }
        return options;
    }

    /** The projects the caller may create into: THE one visibility policy. */
    private static @NonNull List<FieldOption<Integer>> projects(@NonNull AccessContext access) {
        return Projects.optionsOf(Projects.visibleTo(access), id -> id);
    }

    // -- plumbing -------------------------------------------------------------

    private static ActionResult<Object> importError(Conduit conduit, String key) {
        return importErrorText(conduit,
            HohenheimMicrocopy.VIOLATIONS.of(key));
    }

    private static ActionResult<Object> importErrorText(Conduit conduit, Microcopy message) {
        HohenheimFlash.error(conduit, message);
        return HandlerSupport.redirect(
            CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES_IMPORT));
    }
}
