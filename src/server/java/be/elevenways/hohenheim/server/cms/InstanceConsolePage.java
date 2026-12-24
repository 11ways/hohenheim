package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.instance.ConsoleEpisodes;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.LiveConsoleView;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.instance.WorkloadStop;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Console tab on an instance, and its live-console mode: the output terminal (fed by the instance-console channel)
 * and the command form. It is the one tab of the console's modes ({@link ConsoleModes}) in the record strip. The admin
 * CSP (zenit's STRICT_ADMIN) carries ghostty's wasm concessions panel-wide, so this tab is reached by soft navigation
 * like every other. A linked server's app opens it on its master too: its console is that server's channel relayed
 * here, its line the console operation carried there, its kept episodes that server's read (ConsoleEpisodes).
 */
public final class InstanceConsolePage implements ConsoleModes.Mode {

    private final @NonNull ConsoleModes modes;

    InstanceConsolePage(@NonNull ConsoleModes modes) {
        this.modes = modes;
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_console"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("console"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.CONSOLE; }
    @Override public @NonNull Icon icon() { return Icon.of("terminal"); }

    @Override
    public @NonNull Microcopy hint() {
        return HohenheimMicrocopy.CONSOLE_MODE.of("console");
    }

    /**
     * The live console is offered only where the console operation is offered on THIS record -- the offer its socket
     * admits through, so a generated instance's console is never offered here.
     *
     * AIDEV-NOTE: this shipped ungated, which made the page a wider door than the socket
     * it fronts: the live terminal's handshake demands CONSOLE (InstanceConsoleHandler)
     * and the command form's POST demands it too, but {@link #addStoredLogs} reads
     * InstanceLogModel directly and rendered every RETAINED console episode to anyone the
     * resource's view-only scope let through. Same output, same capability. The TAB is wider (any mode offered, see
     * {@link #visibleFor}); the console's own output still renders only under this gate.
     */
    @Override
    public boolean offers(@NonNull Row record, @NonNull AccessContext accessContext) {
        return InstanceOperationHandlers.offered(InstanceOperations.CONSOLE_COMMAND, accessContext, record);
    }

    /**
     * The tab is in the strip while any console mode is offered; zenit-cms 404s it otherwise.
     *
     * AIDEV-NOTE: whether a linked server's app HAS a console is what that server told, silent now or not: a silent
     * server's offers are all hidden, so asking those alone answered "Page not found" where the tab gate says that
     * the server does not answer (RecordTabGate.Verdict.Silent), which also keeps the tab out of the strip meanwhile.
     */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext accessContext) {
        return this.modes.anyOffered(record, accessContext)
            || InstanceOperationHandlers.offeredBeforeSilence(InstanceOperations.CONSOLE_COMMAND, accessContext,
                record);
    }

    /** A linked server's app opens it too, where the console operation is offered as that server tells. */
    @Override
    public boolean servesHeld() {
        return true;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        if (!this.offers(instance, request.access())) {
            // The tab is reachable because another mode is offered: render that mode, never this one's output.
            ConsoleModes.Mode other = this.modes.firstOfferedBesidesHub(instance, request.access());
            if (other == null) {
                throw new IllegalStateException("Console tab rendered with no mode offered on instance "
                    + instance.get(InstanceModel.ID));
            }
            return other.render(request, instance);
        }
        Map<String, Object> vars = this.modes.vars(request, instance, this);
        this.addStoredLogs(request, vars, instance);
        vars.put("console", liveConsole(request, instance));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_CONSOLE, vars);
    }

    /** How many of its last lines a stopped app's console shows, quiet, where its live output stood. */
    private static final int LAST_LINES = 14;

    /**
     * The app's live console as every page showing it draws it ({@code hohenheim:cms/live-console}): this tab and a
     * game server's Play tab, one console in two places. Its command line lands back on the page it is drawn on. While
     * nothing runs it shows the last lines its newest kept episode ended with.
     *
     * AIDEV-NOTE: no gate of its own: a page draws it only where {@link #offers} holds, the console operation's own
     * offer, which its channel and its command form's POST demand again.
     */
    static @NonNull LiveConsoleView liveConsole(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        // A linked server's app is its kept record: its status as that server keeps it, its template the one this
        // server keeps of that server's, its console that server's (the channel opens it by the app's key here).
        KeptRow held = instance instanceof KeptRow kept ? kept : null;
        // An application runs nothing itself: its console and status are its serving release's, wherever it lives.
        Row runtime = AppRuntimes.of(instance);
        String status = runtime.get(InstanceModel.STATUS);
        boolean running = InstanceModel.STATUS_RUNNING.equals(status) || InstanceModel.STATUS_STARTING.equals(status);
        String stopCommand = (held == null ? WorkloadStop.of(instance)
            : WorkloadStop.of(instance, keptTemplate(held))).command();
        // The console's shape is the kind setting's fact (ConsoleKind, one home): an
        // interactive terminal takes keystrokes on the channel and has no command form.
        // An unknown token renders the plain shape; the deploy already refused it.
        Object settings = instance.get(InstanceModel.SETTINGS);
        ConsoleKind consoleKind = settings instanceof Map<?, ?> map
            ? ConsoleKind.declaredIn(RawValues.map(map)) : ConsoleKind.PLAIN;
        String subject = held != null ? held.listKey() : String.valueOf((Object) instance.get(InstanceModel.ID));
        return new LiveConsoleView(
            running,
            consoleKind != null && consoleKind.interactive(),
            stopCommand == null ? "" : stopCommand,
            running ? "" : lastLines(request, instance),
            HohenheimChannels.INSTANCE_CONSOLE.getId().toString(),
            subject,
            // The command form is the placed console operation's own invoke, its line asked here instead of in the
            // action's dialog: the form posts the confirmation proof the dialog would, and lands back on this page.
            CmsRoutes.invoke(request.panelSlug(), HohenheimSlugs.INSTANCES, InstanceOperations.CONSOLE_COMMAND.id())
                .with(CmsEndpoints.SUBJECT_PARAM, subject),
            CmsConfirmation.FIELD,
            CmsConfirmation.PLAIN_PROOF,
            // AIDEV-NOTE: the hidden field NAME comes from the framework constant --
            // ReturnTarget is server-only, so the common template cannot reach it.
            ReturnTarget.PARAM,
            ReturnTarget.capture(conduit));
    }

    /** @return the template a linked server keeps of the one its app was made from, null for none */
    private static @Nullable Row keptTemplate(@NonNull KeptRow app) {
        Object templateId = app.get(InstanceModel.TEMPLATE_ID);
        return templateId == null ? null : ClusterLists.byKey(Models.get(InstanceTemplateModel.class),
            InstanceTemplateModel.MODEL_ID).get(ClusterLists.sibling(app, templateId));
    }

    /**
     * @return the last lines of the app's newest kept console episode (redacted at ingest), read where the app lives;
     *         empty when it kept none
     */
    private static @NonNull String lastLines(@NonNull PanelRequest request, @NonNull Row instance) {
        List<Map<String, Object>> newest = episodes(request, instance, Map.of(ConsoleEpisodes.SELECTED,
            ConsoleEpisodes.NEWEST), 1);
        String text = newest == null || newest.isEmpty() ? null : (String) newest.getFirst().get(ConsoleEpisodes.TEXT);
        return Objects.requireNonNullElse(ConsoleEpisodes.lastLines(text, LAST_LINES), "");
    }

    /**
     * The app's kept console episodes as {@link ConsoleEpisodes} serves them where the app lives.
     *
     * AIDEV-NOTE: a refused read (the server holding a linked app does not answer now) leaves the live console standing:
     * the tab says the episodes could not be read instead of failing whole.
     *
     * @return null when the read was refused
     */
    private static @Nullable List<Map<String, Object>> episodes(@NonNull PanelRequest request, @NonNull Row instance,
                                                                @NonNull Map<String, String> asked, int limit) {
        try {
            return CarriedReads.page(ConsoleEpisodes.READ, instance, asked, null, limit, request.access()).rows();
        } catch (DomainRefusal refused) {
            return null;
        }
    }

    /**
     * The kept console episodes of the instance's runtime, and the one {@code ?log=<id>} selects, read where the app
     * lives (ConsoleEpisodes). Retention without a reader would be storage for nobody, so the history the sweeper
     * prunes is the history this tab renders.
     */
    private void addStoredLogs(@NonNull PanelRequest request, @NonNull Map<String, Object> vars,
                               @NonNull Row instance) {
        Object instanceId = instance.get(InstanceModel.ID);
        String panel = request.panelSlug();
        // A linked server's app's episode links lead back to its page here, under its key among every server's.
        Object pageKey = instance instanceof KeptRow held ? held.listKey() : instanceId;
        List<Map<String, Object>> logs = new ArrayList<>();
        List<Map<String, Object>> episodes = episodes(request, instance, Map.of(), ConsoleEpisodes.LISTED);
        vars.put("storedLogsUnreadable", episodes == null);
        for (Map<String, Object> episode : episodes == null ? List.<Map<String, Object>>of() : episodes) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("id", episode.get(ConsoleEpisodes.ID));
            entry.put("target", logTarget(panel, pageKey, String.valueOf(episode.get(ConsoleEpisodes.ID))));
            entry.put("handle", episode.get(ConsoleEpisodes.HANDLE));
            entry.put("lineCount", episode.get(ConsoleEpisodes.LINE_COUNT));
            // The ISO instant; the template words it in the viewer's zone (pl-relative-time, Dates.absoluteText).
            entry.put("createdAtIso", episode.get(ConsoleEpisodes.CREATED_AT));
            logs.add(entry);
        }
        vars.put("storedLogs", logs);

        // A malformed id reads as null: the page renders with no selection.
        Integer selected = CmsSupport.prefill(request.conduit(), MalformedQuery.ABSENT, HohenheimParams.SELECTED_LOG);
        String text = "";
        String atIso = "";
        if (selected != null && episodes != null) {
            List<Map<String, Object>> chosen = episodes(request, instance,
                Map.of(ConsoleEpisodes.SELECTED, String.valueOf(selected)), 1);
            if (chosen != null && !chosen.isEmpty()) {
                // Already redacted at ingest, and still the workload's stdout VERBATIM:
                // it leaves here as TEXT and the template renders it as a text node.
                text = String.valueOf(chosen.getFirst().get(ConsoleEpisodes.TEXT));
                atIso = String.valueOf(chosen.getFirst().get(ConsoleEpisodes.CREATED_AT));
            }
        }
        vars.put("selectedLogText", text);
        vars.put("selectedLogAtIso", atIso);
    }

    /** This tab, with one stored episode selected. */
    private static @NonNull RouteTarget logTarget(@NonNull String panel, @NonNull Object pageKey,
                                                  @NonNull String logId) {
        return CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCES, pageKey, HohenheimSlugs.Tab.CONSOLE)
            .with(HohenheimParams.SELECTED_LOG, Objects.requireNonNull(RawValues.parsedInt(logId),
                "an episode's id"));
    }

}
