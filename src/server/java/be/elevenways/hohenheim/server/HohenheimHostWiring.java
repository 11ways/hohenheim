package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.server.cluster.KeptArchive;
import be.elevenways.hohenheim.server.cms.AdminSources;
import be.elevenways.hohenheim.server.cms.HohenheimPanel;
import be.elevenways.hohenheim.server.cms.ManagePanel;
import be.elevenways.hohenheim.server.cms.RoleGatedKindReads;
import be.elevenways.hohenheim.server.project.ProjectDoors;
import be.elevenways.hohenheim.server.sandbox.SandboxDoor;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.zenit.auth.server.ZenitAuthModule;
import be.elevenways.zenit.cms.server.boot.CmsBoot;
import be.elevenways.zenit.cms.server.page.CmsPanels;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.ZenitModule;
import be.elevenways.zenit.common.brand.HostProduct;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Set;

/**
 * The one owner of every wiring an incoming request depends on: the client
 * script location, all HTTP/WebSocket endpoint handlers, the two CMS panels and
 * the native security engine, installed at the MODULES boot stage.
 *
 * AIDEV-NOTE: a discovered {@link ZenitModule} ON PURPOSE, exactly like
 * {@link HohenheimWriteHooks}, because the ordering is the whole point. This
 * used to sit AFTER {@code ServerZenitRuntime.main(args)} in
 * {@code ServerMain.main}, which returns only once the STARTHTTP stage (weight
 * 50) has already bound the listener -- so there was a live window in which
 * {@code /ws/dev-tunnel} and {@code /ws/terminal} still carried their
 * placeholder factory (zenit answers that with
 * "WebSocket handler factory returned null"), every HTTP endpoint below was
 * unhandled, and no panel or resource was registered, which makes every
 * {@code /admin/...} URL a 404. MODULES (200) completes before STARTHTTP (50)
 * binds, and MODELS (300) already ran, which is the constraint the old comment
 * named: the panels' resources resolve model singletons. Discovery also means
 * the test harness cannot wire a DIFFERENT order than production -- it used to,
 * which is why the split could survive a green suite.
 *
 * AIDEV-NOTE: runs after {@link ZenitAuthModule}: both panels carry zenit-auth's users and roles resources and the
 * request wiring below reads its installed services, so auth is installed before this module, in production and in
 * every test host alike (the discovered module replaced the host's own ZenitAuth.init call). It runs before
 * {@link CmsBoot}, which walks every registered panel (reserved-slug checks, the derived record sources of each
 * panel's resources): both Hohenheim panels must exist by then. BootWiringWindowTest pins that order.
 *
 * @author Jelle De Loecker
 */
public final class HohenheimHostWiring implements ZenitModule {

    @Override
    public @NonNull Set<String> initializesAfter() {
        return Set.of(ZenitAuthModule.class.getName());
    }

    @Override
    public @NonNull Set<String> initializesBefore() {
        return Set.of(CmsBoot.class.getName());
    }

    @Override
    public void init() {
        Zenit.getHawkeye().setClientScriptLocation("/cms.js");

        // Endpoint handlers, including the real DEV_TUNNEL and PROCESS_TERMINAL
        // WebSocket handler factories that replace the declaration placeholders.
        HohenheimHandlers.init();

        // The admin panel and the delegated operator panel: registering them is
        // what makes the generic /{panel}/... CMS routes resolve to anything.
        new HohenheimPanel();
        new ManagePanel();
        // The admin sources that outgrow the zenit-cms-derived defaults (projections the
        // dependent pickers narrow on), declared where their edit link and inline create
        // can be spelled too; explicit-beats-derived is boot-order independent.
        AdminSources.register();
        // The /manage wiring a request depends on, installed HERE, never as a
        // Panel-constructor side effect: the eligibility computation (grant-holding
        // tenants pass the panel's ACCESS permission) and the scoped SiteModel
        // record source must both exist before STARTHTTP binds.
        ManagePanel.installEligibility();
        ManagePanel.registerSiteSource();
        // Who reads the codes of the kinds a role's panel entries alone used to judge, on every role set alike.
        RoleGatedKindReads.declare();
        // The AI models' own panel, and the look a model takes at what was started over SSH.
        HohenheimAi.install();
        // GET /: operators land on /admin (landingWeight 50), manage-only
        // tenants on /manage (default 100), nobody-with-a-panel gets a refusal.
        CmsPanels.installLandingRedirect();
        // A project's addresses: doors where its people sign in and find only its things (ProjectDoors).
        ProjectDoors.install();
        // The sandbox door: the sandbox routes alone, on a listener of their own for this server's apps that hold a
        // sandbox budget; it listens nowhere until the sandbox sweep finds such an app (SandboxDoor).
        SandboxDoor.install();
        // What seals the recovery archive is changed by who may see all it holds (KeptArchive).
        KeptArchive.install();

        // Native security engine: local event sink, event vocabulary, own-IP
        // guard, nftables setup + resync, ban-cache warmup. Before the first
        // request rather than after it, so no request escapes the ban cache.
        HohenheimSecurity.boot();

        // The product this host runs, named where no brand is: the API keys page's "Hohenheim assistant" preset and
        // its empty page ("use Hohenheim as you") read it, and Zenit stands otherwise.
        HostProduct.SEAM.install(() -> "Hohenheim");
    }
}
