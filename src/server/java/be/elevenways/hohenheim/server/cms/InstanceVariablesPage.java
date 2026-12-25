package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceVariableLine;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.NodeHeap;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.ActionState;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * An app's Variables tab: its own variables, a secret one never shown, each set, replaced and removed where the app
 * lives, so an administrator rotates a key of a linked server's app from here as of one of this server.
 *
 * AIDEV-NOTE: two stores reach an app's environment: these rows, and the map its settings form keeps, over which a
 * row of the same name wins (InstanceVariables.applyToSettings). The settings' names are listed too, never a value,
 * saying which one counts, so the two never contradict each other. A linked server's app lists its rows alone: its
 * settings' map is a secret, which stays home whole.
 * AIDEV-NOTE: a save on a linked server's app is shown by the refresh that answers it: the carrier brings that server's
 * records in step before it answers (ClusterRecords.syncNow).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceVariablesPage implements RecordTab.Rendered<Row> {

    /**
     * Setting a variable: the heading's button asks its name, kind and value; a line's copy carries its variable as the
     * item ({@link #item}), which fixes what it does not ask.
     *
     * AIDEV-NOTE: one action for both, not perItem: the invoke route finds a tab's action by its operation, so one tab
     * places an operation once.
     */
    private static final PanelAction<Row> SET = PanelAction.<Row, String>places(InstanceVariableOperations.SET_VARIABLE,
            ActionPlacement.ROW, (request, key) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_VARIABLE
                .of(InstanceKinds.deploysCode(request.subject()) ? "variable_saved" : "variable_saved_start")
                .withArg("key", String.valueOf(key))))
        .query(CmsEndpoints.ITEM_PARAM)
        .fixed(InstanceVariablesPage::fixed)
        .inputValues(InstanceVariablesPage::opening)
        .confirmation(dialog(HohenheimMicrocopy.INSTANCE_VARIABLE.of("set"), null))
        .build();

    /** Each line's Remove, drawn with its variable as the item. */
    private static final PanelAction<Row> UNSET = PanelAction.<Row, String>places(
            InstanceVariableOperations.UNSET_VARIABLE, ActionPlacement.ROW,
            (request, key) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_VARIABLE
                .of(InstanceKinds.deploysCode(request.subject()) ? "variable_removed" : "variable_removed_start")
                .withArg("key", String.valueOf(key))))
        .perItem(InstanceVariableModel.KEY.getName())
        .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VARIABLE.of("unset"),
            HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_remove_lead"), ActionStyle.DESTRUCTIVE))
        .build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_variables"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_VARIABLE.of("plural"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.VARIABLES; }
    @Override public @NonNull Icon icon() { return Icon.of("sliders"); }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(SET, UNSET);
    }

    /** Every app a person made whose kind takes an environment, and any other that holds variables. */
    @Override
    public boolean visibleFor(@NonNull Row app, @NonNull AccessContext access) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        return kind != null && InstanceOperationHandlers.authored(app)
                && kind.getSchema().getField(InstanceKindFields.ENVIRONMENT_VARIABLES) != null
            || !variables(app).isEmpty();
    }

    /** A linked server's app opens it too: its variables as that server told them, its presses carried there. */
    @Override
    public boolean servesHeld() {
        return true;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row app) {
        String pageUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
            app instanceof KeptRow held ? held.listKey() : app.get(InstanceModel.ID), this.slug()).toUrl();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.INSTANCE_VARIABLE,
            app.get(InstanceModel.NAME)));
        vars.put("head", this.recordHead(request.conduit()));
        vars.put("deploys", InstanceKinds.deploysCode(app));
        vars.put("lines", this.lines(request, app, pageUrl));
        vars.put("set", CmsSupport.tabAction(request, SET, HohenheimSlugs.INSTANCES, app, this.slug(), pageUrl));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_VARIABLES, vars);
    }

    /** @return the app's variables and the names its settings hold, by name, a variable before a setting of its name */
    private @NonNull List<InstanceVariableLine> lines(@NonNull PanelRequest request, @NonNull Row app,
                                                      @NonNull String pageUrl) {
        AccessContext reader = request.access();
        List<InstanceVariableLine> lines = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (Row variable : variables(app)) {
            String key = String.valueOf((Object) variable.get(InstanceVariableModel.KEY));
            VariableKind kind = VariableKind.of(variable.get(InstanceVariableModel.KIND));
            boolean marked = SystemVariables.isMarked(variable);
            keys.add(key);
            lines.add(new InstanceVariableLine("variable:" + key, key, words(kind, reader), kind.isSecret(),
                InstanceVariableParts.plainValue(variable), null, false, marked, null,
                marked ? null : changing(this.offered(request, SET, app, item(kind, key), pageUrl), key, kind),
                marked ? null : removing(this.offered(request, UNSET, app, key, pageUrl), key,
                    InstanceKinds.deploysCode(app))));
        }
        for (String key : settingNames(app, reader)) {
            lines.add(new InstanceVariableLine("setting:" + key, key, words(VariableKind.SECRET, reader), true, null,
                settingsOf(request, app), keys.contains(key), false, null, null, null));
        }
        // What Hohenheim adds when it makes the container is stored nowhere, so it is told from the app as it stands;
        // a linked server's app is not: what decides it (its settings' environment) stays home.
        NodeHeap.Given heap = app instanceof KeptRow || !InstanceOperationHandlers.authored(app) ? null
            : NodeHeap.givenTo(app);
        if (heap != null) {
            lines.add(new InstanceVariableLine("given:" + heap.variable(), heap.variable(),
                words(VariableKind.PLAIN, reader), false, heap.option(), null, false, true, reader.text(heap.said()),
                null, null));
        }
        // Alphabetical whatever the case, and stable: a variable was added before the setting of its name.
        lines.sort(Comparator.comparing(InstanceVariableLine::key, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(InstanceVariableLine::key));
        return List.copyOf(lines);
    }

    private @Nullable InvokeActionState offered(@NonNull PanelRequest request, @NonNull PanelAction<Row> action,
                                                @NonNull Row app, @NonNull String item, @NonNull String pageUrl) {
        return CmsSupport.tabAction(request, action, HohenheimSlugs.INSTANCES, app, this.slug(), item, pageUrl);
    }

    /** @return the app's own variables by name; a linked server's app's as this server keeps them, secrets left home */
    private static @NonNull List<? extends Row> variables(@NonNull Row app) {
        if (app instanceof KeptRow kept) {
            return ClusterLists.grouped(Models.get(InstanceVariableModel.class), InstanceVariableModel.MODEL_ID,
                InstanceVariableModel.INSTANCE_ID.getName()).getOrDefault(ClusterLists.sibling(kept, kept.key()),
                List.of());
        }
        Integer id = app.get(InstanceModel.ID);
        return id == null ? List.of() : Models.get(InstanceVariableModel.class).findByInstanceId(id);
    }

    /**
     * @return the names the app's own settings hold an environment value under, by name, for whoever may change those
     *         settings; none for a linked server's app, whose settings travel without them
     */
    private static @NonNull Set<String> settingNames(@NonNull Row app, @NonNull AccessContext reader) {
        Set<String> names = new TreeSet<>();
        if (!(app instanceof KeptRow) && InstanceOperationHandlers.authored(app)
                && InstanceModel.settingsOf(app).get(InstanceKindFields.ENVIRONMENT_VARIABLES) instanceof Map<?, ?> map
                && HohenheimAccess.reachesRecord(reader, InstanceModel.MODEL_ID, app.get(InstanceModel.ID),
                    HohenheimCapabilities.CONFIG)) {
            map.keySet().forEach(name -> names.add(String.valueOf(name)));
        }
        return names;
    }

    private static @NonNull RouteTarget settingsOf(@NonNull PanelRequest request, @NonNull Row app) {
        return CmsRoutes.detail(request.panelSlug(), HohenheimSlugs.INSTANCES, app.get(InstanceModel.ID));
    }

    private static @NonNull String words(@NonNull VariableKind kind, @NonNull AccessContext reader) {
        return reader.text(HohenheimMicrocopy.VARIABLE_KIND.of(kind.token()));
    }

    /**
     * What a line's copy of the set carries: the kind its variable had when the line was drawn, then its name.
     *
     * AIDEV-NOTE: the drawn kind, never the stored one read again at the press: a Replace asks a secret alone, so one
     * pressed after its variable turned plain or went away would land as an empty plain value.
     */
    private static @NonNull String item(@NonNull VariableKind kind, @NonNull String key) {
        return kind.token() + ":" + key;
    }

    /** @return the pressed line's drawn kind and name, null for the heading's button, which asks both */
    private static Map.@Nullable Entry<VariableKind, String> itemOf(@NonNull PanelRequest request) {
        String item = request.conduit().getParameter(CmsEndpoints.ITEM_PARAM);
        if (item == null) {
            return null;
        }
        int end = item.indexOf(':');
        return Map.entry(VariableKind.of(end < 0 ? null : item.substring(0, end)), item.substring(end + 1));
    }

    /** What a line's copy never asks: its variable's name, and a secret's kind, which a plain value may not replace. */
    private static @NonNull Map<String, @Nullable Object> fixed(@Nullable Row app, @NonNull PanelRequest request) {
        Map.Entry<VariableKind, String> item = itemOf(request);
        Map<String, @Nullable Object> fixed = new LinkedHashMap<>();
        if (item != null) {
            fixed.put(InstanceVariableModel.KEY.getName(), item.getValue());
            if (item.getKey().isSecret()) {
                fixed.put(InstanceVariableModel.KIND.getName(), VariableKind.SECRET.token());
            }
        }
        return fixed;
    }

    /** What a line's copy opens with: a plain variable's kind and value; a secret's field opens empty. */
    private static @NonNull Map<String, Object> opening(@Nullable Row app, @NonNull PanelRequest request) {
        Map.Entry<VariableKind, String> item = itemOf(request);
        if (item == null || app == null) {
            return Map.of();
        }
        for (Row variable : variables(app)) {
            String value = InstanceVariableParts.plainValue(variable);
            if (value != null && item.getValue().equals(variable.get(InstanceVariableModel.KEY))) {
                return Map.of(InstanceVariableModel.KIND.getName(), VariableKind.PLAIN.token(),
                    InstanceVariableModel.PLAIN_VALUE.getName(), value);
            }
        }
        return Map.of();
    }

    private static @NonNull ConfirmationSpec dialog(@NonNull Microcopy title, @Nullable Microcopy body) {
        ConfirmationSpec.Builder dialog = ConfirmationSpec.builder().title(title)
            .confirmLabel(HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_save")).style(ActionStyle.DEFAULT);
        return body == null ? dialog.build() : dialog.body(body).build();
    }

    /** @return the set as a line offers it: Change for a plain variable, Replace for a secret, its dialog naming it */
    private static @Nullable InvokeActionState changing(@Nullable InvokeActionState set, @NonNull String key,
                                                        @NonNull VariableKind kind) {
        if (kind.isSecret()) {
            return drawn(set, HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_replace"),
                dialog(HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_replace_title").withArg("key", key),
                    HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_replace_lead")));
        }
        return drawn(set, HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_change"),
            dialog(HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_change_title").withArg("key", key), null));
    }

    /** @return the removal as a line offers it, its dialog naming the variable and when the app loses it */
    private static @Nullable InvokeActionState removing(@Nullable InvokeActionState unset, @NonNull String key,
                                                        boolean deploys) {
        return drawn(unset, HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_remove"), ConfirmationSpec.builder()
            .title(HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_remove_title").withArg("key", key))
            .body(HohenheimMicrocopy.INSTANCE_VARIABLE
                .of(deploys ? "variable_remove_lead" : "variable_remove_lead_start"))
            .confirmLabel(HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_remove"))
            .style(ActionStyle.DESTRUCTIVE).build());
    }

    /** @return the offered press under a line's own label and dialog, its target, gate and input unchanged */
    private static @Nullable InvokeActionState drawn(@Nullable InvokeActionState offered, @NonNull Microcopy label,
                                                     @NonNull ConfirmationSpec dialog) {
        return offered == null ? null : new InvokeActionState(offered.id(), label, offered.icon(), offered.style(),
            offered.target(), ActionState.ConfirmationState.of(dialog, offered.confirmation() == null ? null
                : offered.confirmation().input()), offered.description(), offered.disabledReason(),
            offered.menuGroup());
    }
}
