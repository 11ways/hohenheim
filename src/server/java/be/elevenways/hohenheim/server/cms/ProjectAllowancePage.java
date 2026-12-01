package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A project's "What it may use" tab, the operator's (board FO135 Project-May-Use): the one allowance operation's form
 * (ProjectAllowanceParts.SET) over the project, opened with what it may use now and saved through the hosting panel's
 * one invoke route, its Save in the page's heading as a record form's.
 *
 * AIDEV-NOTE: hide AND enforce: the tab answers 404 for anyone but the operator, as the operation's gate refuses them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAllowancePage implements RecordTab.Rendered<Row> {

    private static final PanelAction<Row> SAVE = ProjectAllowanceParts.pageAction();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("project_allowance"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.PROJECT.of("allowance"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.USE; }
    @Override public @NonNull Icon icon() { return Icon.of("list-check"); }

    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext accessContext) {
        return HohenheimAccess.isAdmin(accessContext);
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(SAVE);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row project) {
        Conduit conduit = request.conduit();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.PROJECT, project.get(ProjectModel.NAME)));
        vars.put("head", recordHead(conduit));
        if (PageActions.open(request, this, project, SAVE.id(), ProjectAllowanceParts.currentValues(project))
                instanceof PageActions.Form form) {
            vars.put("document", form.state());
            vars.put("formSave", form.headSave(request));
        }
        return new RenderTemplateResult(HohenheimTemplateIds.PROJECT_ALLOWANCE, vars);
    }
}
