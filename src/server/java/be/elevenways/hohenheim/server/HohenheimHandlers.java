package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.server.cms.ComputerConnectPart;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.instance.AppLinkOperationHandlers;
import be.elevenways.hohenheim.server.instance.AppReach;
import be.elevenways.hohenheim.server.instance.CertificateHandOverOperationHandlers;
import be.elevenways.hohenheim.server.instance.KerberosKdcOperationHandlers;
import be.elevenways.hohenheim.server.instance.ConsoleEpisodes;
import be.elevenways.hohenheim.server.instance.InstanceAttachmentOperationHandlers;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimPaths;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.api.DevNamespaceApi;
import be.elevenways.hohenheim.server.api.DnsZoneApi;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaceOperations;
import be.elevenways.hohenheim.server.api.HostApi;
import be.elevenways.hohenheim.server.api.PaasApi;
import be.elevenways.hohenheim.server.application.DeployLogHandler;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.cluster.ClusterHandlers;
import be.elevenways.hohenheim.server.cms.*;
import be.elevenways.hohenheim.server.database.DatabaseApi;
import be.elevenways.hohenheim.server.files.InstanceFileEndpoints;
import be.elevenways.hohenheim.server.game.GameDomainOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceApi;
import be.elevenways.hohenheim.server.instance.InstanceBackupOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceChildDeletes;
import be.elevenways.hohenheim.server.instance.InstanceConsoleHandler;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.instance.InstanceFigureHandler;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.server.instance.InstanceStatsHandler;
import be.elevenways.hohenheim.server.instance.ServerStatsHandler;
import be.elevenways.hohenheim.server.instance.InstanceTemplateHandlers;
import be.elevenways.hohenheim.server.instance.TemplateVariables;
import be.elevenways.hohenheim.server.preview.PreviewOperationHandlers;
import be.elevenways.hohenheim.server.recovery.RecoverySheet;
import be.elevenways.hohenheim.server.sitetype.SiteRequestHandler;
import be.elevenways.hohenheim.server.source.GitProviderOperationHandlers;
import be.elevenways.hohenheim.server.sandbox.SandboxApi;
import be.elevenways.hohenheim.server.speed.SpeedHeld;
import be.elevenways.hohenheim.server.vpn.VpnReachHandlers;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.forms.server.path.FilesystemBrowserRegistry;
import be.elevenways.zenit.forms.server.path.FilesystemBrowserSource;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Installs the host-declared endpoints beside the zenit-cms panel: the health check,
 * the automation API, and every domain handler class in this package.
 */
public final class HohenheimHandlers {

    /**
     * The server-files browser source.
     *
     * AIDEV-NOTE: one instance per JVM on purpose: the filesystem-source registry refuses a second, different source
     * under a taken id, and a JVM that boots twice (test hosts) runs {@link #init} twice; re-adding the same instance
     * is the registry's no-op.
     */
    private static final FilesystemBrowserSource SERVER_FILES = FilesystemBrowserSource.of(
        HohenheimPaths.SERVER_FILES, HohenheimPanel.ACCESS, Path.of("/"));

    private HohenheimHandlers() {
    }

    public static void init() {
        FilesystemBrowserRegistry.INSTANCE.register(SERVER_FILES);
        initHealth();
        InstanceTemplateHandlers.init();
        CertificateHandlers.init();
        DnsZoneHandlers.initZones();
        GitProviderHandlers.init();
        VpnReachHandlers.init();
        DnsRecordApiHandlers.init();
        DnsPeerApiHandlers.init();
        DynamicDnsHandlers.init();
        ReportInHandlers.init();
        ClusterHandlers.init();
        DatabaseHandlers.init();
        DatabasePower.init();
        HostMediaHandlers.init();
        InstanceDeploymentsPage.registerPart();
        ComputerConnectPart.registerPart();
        ComputerConnectLinks.init();
        HostMediaTab.registerPart();
        SpeedTab.registerPart();
        SystemTab.registerParts();
        SiteAccessLogPage.registerPart();
        AppsSendingReads.registerPart();
        SiteControlHandlers.initInstanceConsole();
        SiteControlHandlers.initDevTunnel();
        DevNamespaceOperations.init();
        DevNamespaceApi.init();
        SandboxApi.init();
        initApi();
        InstanceOperationHandlers.init();
        InstancePurges.init();
        TemplateVariables.init();
        DeployReads.init();
        PreviewOperationHandlers.init();
        SiteOperationHandlers.init();
        SignedLinkSecrets.init();
        PutOnline.init();
        GitProviderOperationHandlers.init();
        GameDomainOperationHandlers.init();
        InstanceBackupOperationHandlers.init();
        InstanceChildDeletes.init();
        InstanceAttachmentOperationHandlers.init();
        AppLinkOperationHandlers.init();
        CertificateHandOverOperationHandlers.init();
        KerberosKdcOperationHandlers.init();
        AppReach.init();
        EnvironmentParts.init();
        InstanceScheduleOperationHandlers.init();
        StackOperations.init();
        InstanceApi.init();
        PaasApi.init();
        DatabaseApi.init();
        HostApi.init();
        DnsZoneApi.init();
        InstanceFileEndpoints.init();
        InstanceStatsHandler.init();
        ServerStatsHandler.init();
        InstanceConsoleHandler.init();
        ConsoleEpisodes.init();
        SpeedHeld.init();
        SystemHeld.init();
        ServerSshKeysTab.init();
        InstanceFigureHandler.init();
        DeployLogHandler.init();
        TrafficActivityHandler.init();
        TrafficTvLinks.init();
        ServerScreenPages.init();
        BorgSheet.init();
        RecoverySheet.init();
    }

    // -----------------------------------------------------------------------
    // Automation API: znit_ bearer keys (zenit-auth). State-changing calls
    // REFUSE session principals -- only header-carried API keys may act, which
    // is what makes the csrfExempt declaration safe.
    // -----------------------------------------------------------------------

    private static void initApi() {
        HohenheimEndpoints.API_SITES.setHandler(conduit -> {
            List<Map<String, Object>> sites = new ArrayList<>();
            var proxy = ServerMain.getProxyServer();
            for (Row site : Models.get(SiteModel.class).find().all()) {
                Integer siteId = site.get(SiteModel.ID);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", siteId);
                entry.put("name", site.get(SiteModel.NAME));
                entry.put("slug", site.get(SiteModel.SLUG));
                entry.put("type", String.valueOf(site.get(SiteModel.UPSTREAM_KIND)));
                entry.put("enabled", Boolean.TRUE.equals(site.get(SiteModel.ENABLED)));
                SiteRequestHandler handler = proxy != null && siteId != null
                    ? proxy.getDispatcher().findHandlerBySiteId(siteId) : null;
                entry.put("health", handler != null
                    ? BlastString.lower(handler.getHealth().name()) : "unknown");
                sites.add(entry);
            }
            return HandlerSupport.json(Map.of("sites", sites));
        });

        HohenheimEndpoints.API_SITES_DEPLOY.setHandler(conduit -> {
            if (ApiConduits.requireKey(conduit) == null) {
                return null;
            }
            Integer siteId = conduit.getParameter(HohenheimEndpoints.SITE_ID);
            Row site = Models.get(SiteModel.class).findById(siteId);
            Integer applicationId = site == null ? null : site.get(SiteModel.INSTANCE_ID);
            if (applicationId == null) {
                conduit.notFound();
                return null;
            }
            // The legacy route keeps its answer shape; the gate and the hand-off are the
            // v1 lane's own, so the two doors cannot drift apart on who may deploy.
            return PaasApi.queueDeploy(conduit, applicationId,
                Map.of("status", "queued", "site", siteId));
        });
    }

    private static void initHealth() {
        // GET / is owned by zenit-cms's landing redirect (CmsPanels, installed by
        // HohenheimHostWiring): operators land on /admin, manage-only tenants on /manage.
        HohenheimEndpoints.HEALTH.setHandler(conduit ->
            HandlerSupport.json(Map.of("status", "ok")));
    }

    /**
     * The Fetch-Metadata cross-site decision, kept here as the name the guard test asks for;
     * the implementation lives with the rest of the shared plumbing.
     */
    static boolean isCrossSiteFetch(@Nullable String secFetchSite) {
        return HandlerSupport.isCrossSiteFetch(secFetchSite);
    }
}
