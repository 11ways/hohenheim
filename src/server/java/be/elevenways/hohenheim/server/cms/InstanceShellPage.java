package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceShell;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Shell tab on an instance: an interactive terminal inside the workload, as the workload's
 * own non-root uid. The admin CSP (zenit's STRICT_ADMIN) carries ghostty's wasm concessions
 * panel-wide, so this tab is reached by soft navigation like every other.
 *
 * The page makes NO authorization decision of its own: it shows exactly where the open-shell
 * operation is offered, the offer the WebSocket handshake admits through, and {@code InstanceShell}
 * asks the {@code shell} capability again on its own funnel. Hide AND enforce -- zenit-cms 404s an
 * unoffered slug, so {@link #visibleFor} gates the route as well as the nav.
 */
public final class InstanceShellPage implements ConsoleModes.Mode {

    private final @NonNull ConsoleModes modes;

    InstanceShellPage(@NonNull ConsoleModes modes) {
        this.modes = modes;
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_shell"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("shell"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SHELL; }
    @Override public @NonNull Icon icon() { return Icon.of("terminal"); }

    /** A mode of the Console tab, reached through its mode switch. */
    @Override public boolean inTabs() { return false; }

    @Override
    public @NonNull Microcopy hint() {
        return HohenheimMicrocopy.CONSOLE_MODE.of("shell");
    }

    /**
     * The tab exists only for a principal that may actually shell into THIS record.
     *
     * AIDEV-NOTE: the CAPABILITY only -- deliberately not the uid/runtime gate. A workload
     * that cannot carry a shell still renders the tab and states WHY inside it; hiding the
     * tab for that case would make "your operator has not granted this" and "this runtime
     * has no shell lane yet" the same silence, and the second one is a fact the holder of
     * the capability is entitled to read.
     */
    @Override
    public boolean offers(@NonNull Row record, @NonNull AccessContext accessContext) {
        return InstanceOperationHandlers.offered(InstanceOperations.OPEN_SHELL, accessContext, record);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Integer instanceId = instance.get(InstanceModel.ID);
        // An application runs nothing itself: its shell opens in the release serving it, so that release's status.
        String status = ApplicationReleases.runtimeRowOf(instance).get(InstanceModel.STATUS);

        Map<String, Object> vars = this.modes.vars(request, instance, this);
        vars.put("running", InstanceModel.STATUS_RUNNING.equals(status));
        vars.put("maxSessions", InstanceShell.MAX_SESSIONS_PER_INSTANCE);
        vars.put("idleMinutes", (int) (InstanceShell.IDLE_TIMEOUT_MS / 60_000));
        // AIDEV-NOTE: WebSocketEndpoint is not a RouteTarget and has no with(...), and
        // pl-terminal takes a wsUrl STRING anyway, so the socket route is RENDERED from
        // its own declaration here -- endpoint-derived, never concatenated.
        vars.put("shellWsUrl", HohenheimEndpoints.INSTANCE_SHELL.toUrl(
            Map.of(HohenheimEndpoints.INSTANCE_ID, instanceId)));

        // A workload that cannot carry a shell is a NAMED state, not an error banner: a Docker kind built without a
        // streaming lane has no pseudo-terminal, and a root-running workload is refused on purpose to whoever may not
        // exec in it. Both are read HERE so the socket never has to say it.
        InstanceShell.Availability availability = new InstanceShell().availabilityOf(instanceId,
            HohenheimAccess.hasInstanceCapability(request.access(), instanceId, HohenheimCapabilities.EXEC));
        vars.put("available", availability == InstanceShell.Availability.AVAILABLE);
        vars.put("unsupportedRuntime",
            availability == InstanceShell.Availability.NO_RUNTIME_LANE);
        vars.put("runsAsRoot", availability == InstanceShell.Availability.RUNS_AS_ROOT);
        // Why root closes the shell depends on what contains the workload: root in a container is root on the host,
        // root in a virtual machine is not, and its own screen is where one signs in to it.
        InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
        String workload = (kind == null ? WorkloadIsolation.SHARED_KERNEL : kind.isolation()).token();
        vars.put("runsAsRootTitle",
            HohenheimMicrocopy.INSTANCE_SHELL.of("runs_as_root").withFilter("workload", workload));
        vars.put("runsAsRootDescription",
            HohenheimMicrocopy.INSTANCE_SHELL.of("runs_as_root_description").withFilter("workload", workload));

        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_SHELL, vars);
    }
}
