package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.spamservice.SpamserviceUses;
import be.elevenways.hohenheim.spamservice.SpamserviceChoiceState;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.ServiceStatus;
import be.elevenways.spamservice.client.ServiceSummary;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.resource.PanelPage;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Abuse protection tab under Access and THE front door of the abuse-protection subsystem: the spam service's
 * lists and its readiness while it answers, the one statement of board FO138 frame 2b while it does not, and nothing at
 * all while none is set (the tab is then not offered and its address leads to Settings, Abuse protection).
 *
 * AIDEV-NOTE: this page is the reason the five spamservice sub-resources and the reputation page are showInNav(false).
 * The links below are the reachability half of that demotion, so they are covered by AdminNavigationJourneyTest.
 */
public final class SpamserviceOverviewPage extends PanelPage {

    /**
     * One demoted sub-surface: its slug plus the label and hint it already owns, so the
     * front door never spells a second name for a page that has one.
     */
    private record Section(@NonNull String slug, @NonNull Microcopy label,
                           @NonNull Microcopy hint, @NonNull Icon icon) {}

    /** The demoted sub-surfaces, in the order an operator meets them. */
    private static final List<Section> SECTIONS = List.of(
        new Section(HohenheimSlugs.SPAMSERVICE_CLIENTS,
            HohenheimMicrocopy.SPAMSERVICE_CLIENT.of("plural"),
            CmsSupport.navHint(HohenheimMicrocopy.SPAMSERVICE_CLIENT), Icon.of("users")),
        new Section(HohenheimSlugs.SPAMSERVICE_SAMPLES,
            HohenheimMicrocopy.SPAMSERVICE_SAMPLE.of("plural"),
            CmsSupport.navHint(HohenheimMicrocopy.SPAMSERVICE_SAMPLE), Icon.of("file-lines")),
        new Section(HohenheimSlugs.SPAMSERVICE_SECURITY_EVENTS,
            HohenheimMicrocopy.SPAMSERVICE_EVENT.of("plural"),
            CmsSupport.navHint(HohenheimMicrocopy.SPAMSERVICE_EVENT), Icon.of("shield-halved")),
        new Section(HohenheimSlugs.SPAMSERVICE_WORDS,
            HohenheimMicrocopy.SPAMSERVICE_WORD.of("plural"),
            CmsSupport.navHint(HohenheimMicrocopy.SPAMSERVICE_WORD), Icon.of("book")),
        new Section(HohenheimSlugs.SPAMSERVICE_REPUTATION,
            HohenheimMicrocopy.SPAMSERVICE.of("reputation"),
            HohenheimMicrocopy.SPAMSERVICE.of("reputation_hint"),
            Icon.of("magnifying-glass")));

    @Override public @NonNull Identifier id() { return HohenheimIds.id("spamservice_overview"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SPAMSERVICE.of("overview"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.SPAMSERVICE; }
    @Override public @NonNull NavGroup navGroup() { return HohenheimPanel.SECURITY_GROUP; }
    @Override public int navOrder() { return 30; }

    @Override
    public @Nullable Microcopy description() {
        return HohenheimMicrocopy.SPAMSERVICE.of("nav_hint");
    }
    @Override public @NonNull Icon icon() { return Icon.of("shield"); }

    @Override
    public boolean hasInScopeRecords(@NonNull AccessContext access) {
        return SpamserviceConnection.get().snapshot().set();
    }

    /** While none is set the tab is not offered and its address opens Settings, Abuse protection (board FO138 2a). */
    @Override
    public @Nullable RouteTarget opensInstead(@NonNull AccessContext access) {
        return SpamserviceRemoteStore.opensInstead(access);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request) {
        Conduit conduit = request.conduit();
        SpamserviceConnection.Snapshot snapshot = SpamserviceConnection.get().snapshot();
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("title", HohenheimMicrocopy.SPAMSERVICE.of("overview").asString(conduit));
        vars.put("sections", sections(request));
        vars.put("connected", false);
        vars.put("ready", false);
        vars.put("checks", List.of());
        vars.put("summary", Map.of());
        vars.put("error", "");
        SpamserviceClient client = SpamserviceConnection.get().client();
        if (client == null) {
            Microcopy statement = SpamservicePartWords.unavailable(snapshot);
            vars.put("statement", statement == null ? "" : statement.asString(conduit));
            SpamserviceChoiceState part = SpamserviceChoicePage.part(request);
            vars.put("testForm", part == null ? null : part.forms().stream()
                .filter(form -> form.id().equals(part.testForm())).findFirst().orElse(null));
            Row app = snapshot.use() == SpamserviceUse.OWN ? SpamserviceApp.appOf(snapshot.instanceId()) : null;
            vars.put("openUrl", app != null ? InstanceParts.recordRoute(request.panelSlug(), app, null).toUrl()
                : SpamserviceChoicePage.settingsAddress(request.panelSlug()));
            vars.put("openLabel", (app != null
                ? HohenheimMicrocopy.SPAMSERVICE.of("open_app").withArg("app",
                    String.valueOf((Object) app.get(InstanceModel.NAME)))
                : HohenheimMicrocopy.SPAMSERVICE.of("open_settings")).asString(conduit));
            return new RenderTemplateResult(HohenheimTemplateIds.SPAMSERVICE_OVERVIEW, vars);
        }
        try {
            ServiceStatus status = client.status();
            ServiceSummary summary = client.summary();
            SpamserviceConnection.get().answered(SpamserviceUses.ADMIN_PAGES);
            vars.put("connected", true);
            // The readiness FACT off the clientlib's own vocabulary: an unrecognized or absent token parses to
            // UNKNOWN, which is never ready.
            vars.put("ready", status.status().isReady());
            vars.put("checks", status.checks().entrySet().stream().map(entry -> Map.<String, Object>of(
                "name", entry.getKey(), "ok", entry.getValue())).toList());
            vars.put("summary", summary(summary));
        } catch (SpamserviceApiException failure) {
            vars.put("error", SpamservicePartWords.readFailed(failure).asString(conduit));
        }
        return new RenderTemplateResult(HohenheimTemplateIds.SPAMSERVICE_OVERVIEW, vars);
    }

    /** The demoted sub-surfaces as render state: resolved label, hint, icon token and URL. */
    private static @NonNull List<Map<String, Object>> sections(@NonNull PanelRequest request) {
        Conduit conduit = request.conduit();
        List<Map<String, Object>> resolved = new ArrayList<>();
        for (Section section : SECTIONS) {
            resolved.add(Map.of(
                "label", section.label().asString(conduit),
                "hint", section.hint().asString(conduit),
                "icon", section.icon().name(),
                "url", CmsRoutes.list(request.panelSlug(), section.slug()).toUrl()));
        }
        return resolved;
    }

    private static Map<String, Object> summary(ServiceSummary summary) {
        return Map.of("clients", summary.clients(), "activeKeys", summary.activeKeys(),
            "securityEvents", summary.securityEvents(), "spamWords", summary.spamWords(),
            "samples", summary.samples(), "spamSamples", summary.spamSamples(),
            "confirmedSpam", summary.confirmedSpam(), "confirmedHam", summary.confirmedHam());
    }
}
