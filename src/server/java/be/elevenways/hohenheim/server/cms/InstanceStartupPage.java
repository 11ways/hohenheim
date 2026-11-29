package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceStartup;
import be.elevenways.hohenheim.server.instance.WorkloadStop;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * An app's Startup tab: its template's questions as a form, each with its one line of help, a secret never shown; then,
 * read only, how it starts (its start command, image, when it is ready and how it is stopped) as its template says.
 *
 * AIDEV-NOTE: the form is the placed save operation's own ({@link InstanceVariableOperations#SAVE_STARTUP}), its
 * questions scoped per app and its values the answers the workload gets at its next start ({@link InstanceStartup});
 * a reader who may not change them reads the plain answers as a list instead.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceStartupPage implements RecordTab.Rendered<Row> {

    /**
     * Save, and beside it Save and restart (the input's restart answered by its own submit): the answers, then a
     * restart when asked; it lands back on this tab.
     */
    private static final PanelAction<Row> SAVE = PanelAction.<Row, Void>places(InstanceVariableOperations.SAVE_STARTUP,
            ActionPlacement.PAGE, (request, result) -> CmsActionResult.refreshWithToast(
                HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_saved")))
        .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_save"),
            HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_save_lead"), ActionStyle.DEFAULT))
        .inputValues((instance, request) -> InstanceStartup.answers(instance))
        .pressedBy(InstanceVariableOperations.RESTART.getName(),
            HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_save_restart"))
        .selectedByRoute(instance -> String.valueOf((Object) instance.get(InstanceModel.ID)))
        .build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_startup"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.STARTUP; }
    @Override public @NonNull Icon icon() { return Icon.of("sliders"); }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(SAVE);
    }

    /** Only on an app whose template asks something: every other app has no Startup. */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        return InstanceOperationHandlers.authored(record) && InstanceStartup.asks(record);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        AccessContext access = request.access();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", instance.get(InstanceModel.NAME));
        vars.put("head", this.recordHead(request.conduit()));
        PageFormState form = InstanceOperationHandlers.offered(InstanceVariableOperations.SAVE_STARTUP, access,
                instance)
            && PageActions.open(request, this, instance, SAVE.id()) instanceof PageActions.Form opened
            ? opened.state() : null;
        vars.put("form", form);
        vars.put("answers", form != null ? List.of() : readable(instance, access));
        vars.put("starts", new WidgetTree(List.of(howItStarts(instance, access))));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_STARTUP, vars);
    }

    /** The answers as facts, a secret named as kept or unset, never shown. */
    private static @NonNull List<WidgetFact> readable(@NonNull Row instance, @NonNull AccessContext access) {
        List<WidgetFact> facts = new ArrayList<>();
        InstanceStartup.readable(instance).forEach(answer -> facts.add(WidgetFact.of(answer.label(),
            answer.value() != null ? answer.value()
                : access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_secret_kept")))));
        return facts;
    }

    /** How the app starts, as its template declares it: read only here. */
    private static @NonNull WidgetInstance howItStarts(@NonNull Row instance, @NonNull AccessContext access) {
        Map<String, Object> settings = InstanceModel.settingsOf(instance);
        Integer templateId = instance.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId == null ? null : Models.get(InstanceTemplateModel.class).findById(templateId);
        List<WidgetFact> facts = new ArrayList<>();
        String command = template == null ? null : template.get(InstanceTemplateModel.START_COMMAND);
        if (command == null || command.isBlank()) {
            command = settings.get("command") instanceof String declared ? declared : null;
        }
        facts.add(WidgetFact.of(text(access, "startup_start_command"), command != null && !command.isBlank() ? command
            : text(access, "startup_image_command")));
        Object image = settings.get(InstanceKindFields.IMAGE);
        if (image != null) {
            Object tag = settings.get("tag");
            facts.add(WidgetFact.of(text(access, "startup_image"),
                tag == null ? String.valueOf(image) : image + ":" + tag));
        }
        if (template != null) {
            facts.add(WidgetFact.of(text(access, "startup_ready_when"), readiness(template, access)));
        }
        // How it stops is the app's own where it says, else its template's (WorkloadStop, the stop lane's read).
        String stop = WorkloadStop.of(instance).command();
        facts.add(WidgetFact.of(text(access, "startup_stopped_with"), stop != null
            ? access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_stop_console").withArg("command", stop))
            : text(access, "startup_stop_signal")));
        Microcopy lead = template == null ? HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_starts_lead_own")
            : HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_starts_lead")
                .withArg("template", String.valueOf((Object) template.get(InstanceTemplateModel.NAME)));
        return CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_starts"), lead, facts);
    }

    /** @return when the template says its workload is ready, in words */
    private static @NonNull String readiness(@NonNull Row template, @NonNull AccessContext access) {
        ReadinessKind kind = ReadinessKind.forToken(template.get(InstanceTemplateModel.READINESS_KIND));
        String line = template.get(InstanceTemplateModel.READINESS_LINE);
        String target = template.get(InstanceTemplateModel.READINESS_TARGET);
        if (kind == null) {
            return text(access, "startup_ready_unknown");
        }
        return switch (kind) {
            case CONSOLE_LINE -> access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_ready_line")
                .withArg("line", line == null ? "" : line));
            case HTTP -> access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_ready_http")
                .withArg("path", target == null ? "/" : target));
            case PORT -> text(access, "startup_ready_port");
        };
    }

    private static @NonNull String text(@NonNull AccessContext access, @NonNull String key) {
        return access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of(key));
    }
}
