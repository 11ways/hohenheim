package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.devtunnel.DevLease;
import be.elevenways.hohenheim.server.devtunnel.DevLeases;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dev sessions tab on a dev-namespace site: whose namespace it is, the live tunnel registrations currently claiming
 * subdomains, and once a registration token Hohenheim made for the viewer.
 */
public final class SiteDevSessionsPage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("site_dev_sessions"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SITE.of("dev_sessions"); }
    /**
     * Housekeeping, not an everyday destination: the tab lives in the strip's "More"
     * menu so the visible strip stays the handful of tabs an operator opens daily.
     */
    @Override public boolean secondaryTab() { return true; }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.DEV_SESSIONS; }
    @Override public @NonNull Icon icon() { return Icon.of("flask"); }

    @Override
    public boolean visibleFor(@NonNull Row site, @NonNull AccessContext access) {
        return DevNamespaceUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND));
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row site) {
        Conduit conduit = request.conduit();
        Integer siteId = site.get(SiteModel.ID);

        List<Map<String, Object>> sessions = new ArrayList<>();
        for (DevLease lease : DevLeases.forSite(siteId)) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("name", lease.getName());
            entry.put("origin", lease.getOrigin());
            entry.put("registeredAtIso", lease.getRegisteredAt().toString());
            entry.put("streams", lease.getActiveStreams());
            entry.put("from", lease.getRemoteDescription());
            sessions.add(entry);
        }

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.DEV_SESSIONS,
            site.get(SiteModel.NAME)));
        vars.put("siteName", site.get(SiteModel.NAME));
        // Whose namespace it is: the people holding its manage grant (a person's own namespace names him), else
        // nobody's, the operator's, whose clients register with its token.
        Set<String> owners = HohenheimAccess.manageSubjectsOf(siteId);
        vars.put("owner", owners == null || owners.isEmpty() ? ""
            : String.join(", ", HohenheimAccess.subjectLabels(owners).values()));
        vars.put("sessions", sessions);
        vars.put("head", recordHead(conduit));
        // A registration token Hohenheim made for this viewer's account, shown here once (SiteRegistrationTokens).
        vars.put("disclosedToken", Objects.toString(SiteRegistrationTokens.claim(request.access(), siteId), ""));

        return new RenderTemplateResult(HohenheimTemplateIds.SITE_DEV_SESSIONS, vars);
    }
}
