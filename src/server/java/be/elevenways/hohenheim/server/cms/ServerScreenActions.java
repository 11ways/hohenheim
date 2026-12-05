package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.ServerScreenCard;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a server's own screen shows, chosen by an operator: the one operation (on the server's Screen tab, reached
 * from its graphics card's row in Devices, board FO157 screen 6) and the one mechanism behind it and server_set's
 * {@code screen} ({@link #choose}): the choice stored, the screen's link made or ended, the helper asked.
 *
 * AIDEV-NOTE: a page's link is made by the operator's account (a share link needs one), anew at every choice of a
 * page, every earlier link of that server's screen ended first; its address goes to the server's helper alone and is
 * never answered, shown or logged. A choice whose programs are missing is kept and said so: Install what is missing
 * installs them (ProgramUses.SERVER_SCREEN), and the minute's task shows it once a read finds them
 * (ServerScreens.applyWhereNotShown).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerScreenActions {

    /** The choice's own entry: which kind of thing the screen shows. */
    public static final String SHOWS = "shows";

    /** server_set's argument naming what the screen shows. */
    public static final String SCREEN = "screen";

    /** server_set's entry: console, nothing, traffic, an address's code, an app's code or a web address. */
    static final FormEntry SCREEN_ENTRY = Plain.of(StringField.builder(SCREEN)
        .help(HohenheimMicrocopy.HELP.of("server_screen")).build());

    /** Chooses what the server's own screen shows. */
    public static final Operation<Row, OperationInput.Values, Microcopy> SET = StorageAreaActions
        .onServer("set_server_screen")
        .icon(Icon.of("display"))
        .notForAssistants("server_set screen chooses the same by one typed argument, through the same choice")
        .input(OperationInput.derived(form()))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(SET)
            .handle(call -> {
                AccessContext caller = Objects.requireNonNull(call.access(), "a screen is chosen by its caller");
                return choose(call.subject(), chosenFrom(Objects.requireNonNull(call.input()), caller), caller);
            });
    }

    private ServerScreenActions() {
    }

    /** @return the choice's form: the kinds as rows, each kind's own entries shown while it is chosen */
    private static @NonNull FormSpec form() {
        FormSpec.Builder form = FormSpec.builder().add(Select.of(StringField.builder(SHOWS)
                .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_head")).required().build())
            .options(OptionSource.supplied(ServerScreenActions::kinds)).presentation(Select.Presentation.ROWS)
            .clearable(false).build());
        for (ScreenShows shows : ServerScreens.kinds()) {
            for (FormEntry entry : shows.entries()) {
                form.add(entry).showWhen(entry.name(), SHOWS, shows.token());
            }
        }
        return form.build();
    }

    /** @return the kinds as the choice offers them, each with its quiet words */
    private static @NonNull List<FieldOption<String>> kinds() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (ScreenShows shows : ServerScreens.kinds()) {
            options.add(FieldOption.of(shows.token(), shows.label()).withDescription(shows.lead()));
        }
        return options;
    }

    /** @return the choice the form's values name */
    private static ServerScreens.@NonNull Chosen chosenFrom(OperationInput.@NonNull Values values,
                                                           @NonNull AccessContext caller) {
        ScreenShows shows = ServerScreens.KINDS.get(Objects.toString(values.get(SHOWS), ""));
        if (shows == null) {
            throw Violations.ofField(SHOWS, values.get(SHOWS), HohenheimMicrocopy.VIOLATIONS.of("screen_unknown"));
        }
        return new ServerScreens.Chosen(shows, shows.valueFrom(values, caller));
    }

    /**
     * server_set's {@code screen}: what the text names, chosen after the call's other settings were written.
     *
     * @throws Violations naming the argument when the text names nothing a screen shows
     */
    static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text, @NonNull AccessContext caller) {
        if (text == null) {
            return () -> { };
        }
        ServerScreens.Chosen chosen = ServerScreens.parse(String.valueOf(text), caller);
        if (chosen == null) {
            throw Violations.ofField(SCREEN, text, HohenheimMicrocopy.VIOLATIONS.of("screen_unknown"));
        }
        return () -> choose(server, chosen, caller);
    }

    /**
     * THE choice of what a server's own screen shows: refused in words where it cannot be chosen (no display, a
     * helper older than its arms, no address Hohenheim is reached at for a page), else stored, its link made or ended,
     * the helper asked to show it. A page chosen while the screen shows a page of Hohenheim's keeps its link and asks
     * the helper nothing: the open page draws the new choice in place.
     *
     * @return what it did, in words: the screen shows it now, or it waits for programs or the helper's say
     * @throws DomainRefusal {@code screen_refused} in its words
     */
    public static @NonNull Microcopy choose(@NonNull Row server, ServerScreens.@NonNull Chosen chosen,
                                            @NonNull AccessContext caller) {
        String name = ServerPrograms.nameOf(server);
        ScreenShows.Helper helper = chosen.shows().helper();
        if (helper != ScreenShows.Helper.CONSOLE) {
            // The verb runs now: a stored check that refuses it is asked once again first.
            Microcopy not = ServerScreens.notChoosable(PrivilegedHelperCheck.askedForVerb(server,
                PrivilegedHelper.Verb.SCREEN_SHOW));
            if (not != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "screen of " + name + " not chosen",
                    not);
            }
        }
        ServerScreens.Chosen before = ServerScreens.chosen(server);
        ServerScreens.Read read = ServerScreens.readOf(server);
        boolean inPlace = helper == ScreenShows.Helper.PAGE && before.shows().helper() == ScreenShows.Helper.PAGE
            && read != null && read.showing(ScreenShows.Helper.PAGE) && linked(server);
        String address = null;
        if (helper == ScreenShows.Helper.PAGE && !inPlace) {
            Conduit conduit = RouteScope.currentConduit();
            String base = ExternalUrls.requesterBaseOrNull(conduit);
            if (base == null) {
                throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "no base for the screen of " + name,
                    HohenheimMicrocopy.VIOLATIONS.of("screen_no_base").withArg("server", name));
            }
            end(server, caller);
            ShareLinks.Minted minted = ShareLinks.create(caller, TrafficTvLinkLevel.SCREEN_LEVEL,
                ControllerIdentity.recordId(), null, TrafficTvLinkLevel.screenScope(server.get(HostModel.ID)));
            address = TrafficTvLinkLevel.screenUrlFor(base, minted.token());
        } else if (helper != ScreenShows.Helper.PAGE) {
            end(server, caller);
        }
        // The browser that shows an outside page itself is out of the open page's reach: it starts on it anew.
        boolean outside = ServerScreens.addressOf(before) != null
            && ServerScreens.askedOf(server).answer() == ServerScreens.Answer.PAGE;
        ServerScreens.store(server, chosen);
        if (ServerScreens.addressOf(chosen) != null) {
            ServerScreens.askNow(server);
        }
        if (inPlace && !outside) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
                .withArg("shows", chosen.words(name));
        }
        Microcopy shows = chosen.words(name);
        List<String> missing = new ArrayList<>();
        Map<String, Boolean> present = ServerProgramCheck.ask(HostShell.forHost(server),
            ProgramUses.SERVER_SCREEN.neededOn(server));
        for (ServerProgram program : ProgramUses.SERVER_SCREEN.neededOn(server)) {
            if (Boolean.FALSE.equals(present.get(program.command()))) {
                missing.add(program.command());
            }
        }
        if (!missing.isEmpty()) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_programs").withArg("server", name)
                .withArg("shows", shows).withArg("programs", Microcopy.list(missing.stream()
                    .map(Microcopy::literal).toList())).withArg("action", ServerPrograms.INSTALL_ACTION);
        }
        String refused = ServerScreens.apply(server, address);
        if (refused != null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_helper").withArg("server", name)
                .withArg("shows", shows).withArg("said", refused);
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
            .withArg("shows", shows);
    }

    /** @return whether a live link was made for the server's screen */
    private static boolean linked(@NonNull Row server) {
        String scope = TrafficTvLinkLevel.screenScope(server.get(HostModel.ID));
        return ShareLinks.listAt(TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId()).stream()
            .anyMatch(link -> scope.equals(link.scope()) && link.isLive(Now.instant()));
    }

    /** Ends every link made for the server's screen: an open page stops at once. */
    public static void end(@NonNull Row server, @NonNull AccessContext caller) {
        String scope = TrafficTvLinkLevel.screenScope(server.get(HostModel.ID));
        // Asked first: ending needs the record's administration, which a server without a link must not ask for.
        if (ShareLinks.listAt(TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId()).stream()
                .noneMatch(link -> scope.equals(link.scope()))) {
            return;
        }
        ShareLinks.revokeAt(caller, TrafficTvLinkLevel.SCREEN_LEVEL, ControllerIdentity.recordId(),
            link -> scope.equals(link.scope()));
    }

    /** @return the presets that open the choice on what is chosen now */
    private static @NonNull Map<String, Object> presets(@NonNull Row server) {
        ServerScreens.Chosen chosen = ServerScreens.chosen(server);
        Map<String, Object> presets = new LinkedHashMap<>();
        presets.put(SHOWS, chosen.shows().token());
        Integer app = ScreenShowsKinds.appOf(chosen);
        if (app != null) {
            presets.put(ScreenShowsKinds.APP, String.valueOf(app));
        }
        if (ServerScreens.addressOf(chosen) != null) {
            presets.put(ScreenShowsKinds.ADDRESS, chosen.value());
        }
        if (ScreenShowsKinds.trafficOf(chosen) != null && chosen.value() != null) {
            Integer site = HohenheimTraffic.siteOf(chosen.value());
            if (site != null) {
                presets.put(ScreenShowsKinds.SITE, String.valueOf(site));
            }
        }
        return presets;
    }

    /** The Screen tab of a server: kept out of the strip, reached from its graphics card's row in Devices. */
    public static final class Tab implements RecordTab.Rendered<Row> {

        private static final PanelAction<Row> CHOOSE = PanelAction.<Row, Microcopy>places(SET, ActionPlacement.PAGE,
                (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.HOHENHEIM.of("set_server_screen"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show_lead"), ActionStyle.DEFAULT))
            .selectedByRoute(server -> String.valueOf((Object) server.get(HostModel.ID)))
            .build();

        @Override public @NonNull Identifier id() { return HohenheimIds.id("server_screen"); }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_tab"); }
        @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SCREEN; }
        @Override public @NonNull Icon icon() { return Icon.of("display"); }
        @Override public boolean inTabs() { return false; }
        @Override public @Nullable String standsUnder() { return RecordOverview.SLUG; }

        @Override
        public @NonNull List<PanelAction<Row>> actions() {
            return List.of(CHOOSE);
        }

        @Override
        public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
            Conduit conduit = request.conduit();
            String name = ServerPrograms.nameOf(server);
            Microcopy display = ServerScreens.displayWords(server);
            Microcopy waits = ServerScreens.notChoosable(server);
            PageFormState form = null;
            if (waits == null) {
                try {
                    form = PageActions.open(request, this, server, CHOOSE.id(), presets(server))
                        instanceof PageActions.Form opened ? opened.state() : null;
                } catch (DomainRefusal withheld) {
                    form = null;
                }
            }
            ServerScreens.Chosen chosen = ServerScreens.chosen(server);
            ServerScreenCard card = new ServerScreenCard(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_title").withArg("server", name).asString(conduit),
                display == null ? null : display.asString(conduit),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now").withArg("server", name)
                    .withArg("shows", chosen.words(name)).asString(conduit),
                waits == null ? null : waits.asString(conduit), form,
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_note").withArg("server", name).asString(conduit));
            Map<String, Object> vars = new HashMap<>();
            vars.put("title", card.title());
            vars.put("head", recordHead(conduit));
            vars.put("card", card);
            return new RenderTemplateResult(HohenheimTemplateIds.SERVER_SCREEN_CHOICE, vars);
        }
    }
}
