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
import be.elevenways.zenit.cms.server.page.ChildListSections;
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
 * A project's "Address and look" tab, the operator's (board FO135 Project-Address-Look): the Addresses card (its
 * addresses, each with its certificate line, and the field adding one in place), then the Name and mark card, the
 * project_look operation's form, saved from the page's heading as a record form is.
 *
 * AIDEV-NOTE: hide AND enforce: the tab answers 404 for anyone but the operator, as both operations' gates refuse them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAddressPage implements RecordTab.Rendered<Row> {

    private static final PanelAction<Row> ADD = ProjectAddressParts.addAction();
    private static final PanelAction<Row> LOOK = ProjectAddressParts.lookAction();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("project_address_page"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.PROJECT.of("project_address_and_look"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.ADDRESS; }
    @Override public @NonNull Icon icon() { return Icon.of("globe"); }

    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext accessContext) {
        return HohenheimAccess.isAdmin(accessContext);
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(ADD, LOOK);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row project) {
        Conduit conduit = request.conduit();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.PROJECT, project.get(ProjectModel.NAME)));
        vars.put("head", recordHead(conduit));
        vars.put("sections", ChildListSections.embedded(request,
            CmsSupport.rowEntry(request.panel(), HohenheimSlugs.PROJECTS), project, ProjectAddressParts.ADDRESSES));
        vars.put("addressesLead", request.access().text(HohenheimMicrocopy.PROJECT.of("project_addresses_lead")));
        vars.put("panelSlug", request.panelSlug());
        if (PageActions.open(request, this, project, ADD.id()) instanceof PageActions.Form add) {
            vars.put("add", add.state());
        }
        if (PageActions.open(request, this, project, LOOK.id(), ProjectAddressParts.lookValues(project))
                instanceof PageActions.Form look) {
            vars.put("look", look.state());
            vars.put("formSave", look.headSave(request));
        }
        return new RenderTemplateResult(HohenheimTemplateIds.PROJECT_ADDRESS, vars);
    }
}
