package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.PanelPage;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * The server's Traffic page, tab World map: where every site's requests come from, live on a night map.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorldMapPage extends PanelPage {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("traffic_map"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.TRAFFIC_MAP; }
    @Override public @NonNull Icon icon() { return Icon.of("globe"); }
    @Override public @NonNull NavGroup navGroup() { return NavGroup.DEFAULT; }
    @Override public boolean showInNav() { return false; }
    @Override public @Nullable String standsUnder() { return HohenheimSlugs.TRAFFIC; }

    /** A tab of the Traffic page, whose tabs lead back: a title with no trail. */
    @Override public boolean showsTrail() { return false; }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.TRAFFIC_SCREEN.of("traffic_page");
    }

    /** An administrator's, as Activity: every site's traffic. */
    @Override
    public @Nullable Permission requiredPermission() {
        return HohenheimSources.ADMIN_ACCESS;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request) {
        ActivityAsk every = ActivityAsk.every();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", this.label().asString(request.conduit()));
        vars.put("tabs", TrafficActivityPage.tabs(request.panelSlug(), TrafficActivityPage.Tab.MAP));
        vars.put("view", WorldMapReads.view(request.conduit(), every, every.spelled(), true,
            AccessContext.of(request.conduit())));
        // The TV links are made on the Activity tab, for either picture.
        vars.put("tvHref", CmsRoutes.list(request.panelSlug(), HohenheimSlugs.TRAFFIC_ACTIVITY).toUrl() + "#tv-page");
        return new RenderTemplateResult(HohenheimTemplateIds.TRAFFIC_MAP, vars);
    }
}
