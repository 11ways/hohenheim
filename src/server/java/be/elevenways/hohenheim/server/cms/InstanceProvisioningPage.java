package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.ChildListSections;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Provisioning tab on an instance: its template, install state, variables (SECRET
 * VALUES NEVER RENDERED -- key and kind only) and config files.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceProvisioningPage implements RecordTab.Rendered<Row> {

    /** The admin config-file resource's slug; the panel is asked for it, never assumed. */
    private static final String FILE_RESOURCE_SLUG = HohenheimSlugs.INSTANCE_FILES;

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_provisioning"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("provisioning"); }
    /**
     * Housekeeping, not an everyday destination: the tab lives in the strip's "More"
     * menu so the visible strip stays the handful of tabs an operator opens daily.
     */
    @Override public boolean secondaryTab() { return true; }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.PROVISIONING; }
    @Override public @NonNull Icon icon() { return Icon.of("wand-magic-sparkles"); }

    /**
     * Only where it has something to offer: a template, an install step, variables or config files already there, or a
     * driver that can write a config file into the workload (WorkloadLane.CONFIG_FILES). A plain virtual machine has
     * none of these, and an empty tab with an Add file its driver refuses was all it showed. A linked server's
     * workload is judged by what this server keeps of that server, never by this server's rows of its id.
     */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        if (InstanceKinds.offers(record, WorkloadLane.CONFIG_FILES)
                || record.get(InstanceModel.TEMPLATE_ID) != null
                || InstanceModel.isNotableInstallState(record.get(InstanceModel.INSTALL_STATE))) {
            return true;
        }
        if (record instanceof KeptRow kept) {
            String key = ClusterLists.sibling(kept, kept.key());
            return ClusterLists.grouped(Models.get(InstanceVariableModel.class), InstanceVariableModel.MODEL_ID,
                    InstanceVariableModel.INSTANCE_ID.getName()).containsKey(key)
                || !keptFiles(kept).isEmpty();
        }
        Integer instanceId = record.get(InstanceModel.ID);
        return instanceId != null && (Models.get(InstanceVariableModel.class).find()
                .where(InstanceVariableModel.INSTANCE_ID.eq(instanceId)).first() != null
            || !Models.get(InstanceFileModel.class).findByInstanceId(instanceId).isEmpty());
    }

    /**
     * A linked server's workload opens it too, drawn from what this server keeps of that server: its template, its
     * install state, its variables (a secret's value never travels) and its config files, none of them editable here.
     */
    @Override
    public boolean servesHeld() {
        return true;
    }

    /** @return the config files a linked server keeps of its workload */
    private static @NonNull List<KeptRow> keptFiles(@NonNull KeptRow instance) {
        return ClusterLists.grouped(Models.get(InstanceFileModel.class), InstanceFileModel.MODEL_ID,
            InstanceFileModel.INSTANCE_ID.getName()).getOrDefault(ClusterLists.sibling(instance, instance.key()),
            List.of());
    }

    /**
     * AIDEV-NOTE: the variables are the framework's child list section ({@link InstanceVariableParts}), embedded over
     * the instance this tab dispatch already admitted; the page keeps its wrapper, install state and files.
     */
    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        Integer instanceId = instance.get(InstanceModel.ID);
        String panel = request.panelSlug();
        KeptRow held = instance instanceof KeptRow kept ? kept : null;

        // A linked server's workload names its template by that server's key: the template kept of that server.
        Object templateId = instance.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId == null ? null : held != null
            ? ClusterLists.byKey(Models.get(InstanceTemplateModel.class), InstanceTemplateModel.MODEL_ID)
                .get(ClusterLists.sibling(held, templateId))
            : templateId instanceof Integer id ? Models.get(InstanceTemplateModel.class).findById(id) : null;

        // AIDEV-NOTE: the config-file editor is an ADMIN peer, and this page renders under
        // /manage too. Emitting its URLs unconditionally handed every tenant 404 links on
        // their own Provisioning tab. The links are now derived from what the HOSTING PANEL
        // actually offers -- ask the panel, never assume a slug exists -- so /manage renders
        // the same rows read-only and a later decision to delegate the editor lights them up
        // with no change here. A linked server's files are that server's to edit.
        boolean editable = held == null && request.panel().entryBySlug(FILE_RESOURCE_SLUG) != null;

        List<Map<String, Object>> files = new ArrayList<>();
        for (Row file : held != null ? List.<Row>copyOf(keptFiles(held))
                : Models.get(InstanceFileModel.class).findByInstanceId(instanceId)) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("path", file.get(InstanceFileModel.CONTAINER_PATH));
            entry.put("mode", file.get(InstanceFileModel.MODE));
            entry.put("editTarget", editable
                ? CmsRoutes.detail(panel, FILE_RESOURCE_SLUG, file.get(InstanceFileModel.ID)) : null);
            files.add(entry);
        }

        String installState = instance.get(InstanceModel.INSTALL_STATE);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", instance.get(InstanceModel.NAME));
        vars.put("instanceName", instance.get(InstanceModel.NAME));
        vars.put("templateName", template != null
            ? String.valueOf((Object) template.get(InstanceTemplateModel.NAME)) : "");
        vars.put("installState", installState == null ? InstanceModel.INSTALL_NONE : installState);
        vars.put("installStateLabel", HohenheimMicrocopy.INSTALL_STATE.of(
                installState == null ? InstanceModel.INSTALL_NONE : installState));
        // AIDEV-NOTE: the SECOND surface of the same leak InstanceOverview's
        // installError note describes -- this tab renders under /manage too, and the
        // stored text is the daemon's or transport's own. The install-state label above
        // carries the fact; the reason stays on the operator panel.
        String installError = HohenheimSlugs.MANAGE.equals(panel)
            ? null : instance.get(InstanceModel.INSTALL_ERROR);
        vars.put("installError", installError == null ? "" : installError);
        vars.put("sections", ChildListSections.embedded(request,
            CmsSupport.rowEntry(request.panel(), HohenheimSlugs.INSTANCES), instance,
                InstanceVariableParts.PROVISIONING));
        vars.put("panelSlug", panel);
        vars.put("files", files);
        RouteTarget addFileTarget = editable ? CmsRoutes.create(panel, FILE_RESOURCE_SLUG)
            .with(HohenheimParams.INSTANCE_ID_PREFILL, instanceId) : null;
        vars.put("addFileTarget", addFileTarget);
        vars.put("canAddFile", addFileTarget != null);
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_PROVISIONING, vars);
    }

}
