package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.ServerScreenCard;
import be.elevenways.hohenheim.model.HostModel;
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
import be.elevenways.zenit.common.edit.EditContext;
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
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What a server's own screen shows, chosen by an operator: the one operation (on the server's Screen tab, in its strip
 * and reached from its graphics card's row in Devices, board FO157 screen 6) and the one mechanism behind it and
 * server_set's {@code screen} ({@link #choose}): the choice stored with who chose it, a link of a choice of no page
 * ended, the helper asked to show it.
 *
 * AIDEV-NOTE: a page's link is never made here: it is made where its address goes to the helper
 * (ServerScreens.apply, through ServerScreenLinks), as the account that chose, so a choice kept for later (its
 * programs missing, or an app holding the screen's card) opens a live page when it is shown. A choice whose programs
 * are missing is kept and said so: Install what is missing installs them (ProgramUses.SERVER_SCREEN), and the
 * minute's task shows it once a read finds them (ServerScreens.applyWhereNotShown).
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
            .options(OptionSource.dynamic(ServerScreenActions::kinds)).presentation(Select.Presentation.ROWS)
            .clearable(false).build());
        for (ScreenShows shows : ServerScreens.kinds()) {
            for (FormEntry entry : shows.entries()) {
                form.add(entry).showWhen(entry.name(), SHOWS, shows.token());
            }
        }
        return form.build();
    }

    /**
     * @return the kinds as the choice offers them, each with its quiet words, naming the machine chosen for ("Lambik
     *         itself", whichever record of it the form is on), or this server where the form names none
     */
    private static @NonNull List<FieldOption<String>> kinds(@Nullable EditContext context) {
        Object record = context == null ? null : context.record();
        Microcopy server = record instanceof Row row ? Microcopy.literal(ServerScreens.machineOf(row).name())
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_this_server");
        return FieldOption.eachOf(ServerScreens.kinds(), ScreenShows::token,
            shows -> shows.label().withArg("server", server), shows -> shows.lead().withArg("server", server));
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
     * THE choice of what the screen of a server's machine shows, from any record of that machine: refused in words
     * where it cannot be chosen (no shell reaches the machine, whatever is chosen; no display; a helper older than its
     * arms, judged of the record the screen is driven through), else stored with who chose it on the record the
     * machine's screen is kept on (ServerScreens#store), a link of a choice of no page ended, and the helper asked to
     * show it. A page chosen while the screen shows a page of Hohenheim's asks the helper nothing: the open page draws
     * the new choice in place. While an app of any record of the machine has the screen's card nothing is asked of
     * the server at all.
     *
     * @return what it did, in words: the screen shows it now, or it waits for programs or the helper's say (or a page's
     *         link that cannot be made), or it is kept while an app has the screen's card
     * @throws DomainRefusal {@code screen_refused} in its words
     */
    public static @NonNull Microcopy choose(@NonNull Row server, ServerScreens.@NonNull Chosen chosen,
                                            @NonNull AccessContext caller) {
        ServerScreens.Machine machine = ServerScreens.machineOf(server);
        Row keeper = machine.keeper();
        String name = machine.name();
        Microcopy unreached = ServerScreens.unreached(machine);
        if (unreached != null) {
            throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "screen of " + name + " not chosen",
                unreached);
        }
        ScreenShows.Helper helper = chosen.shows().helper();
        // An app that has the card whole makes the screen its monitor: the choice is kept for when the card is the
        // server's again, the helper is not asked (its stored check judges), and the read's missing display is the
        // app's, not a refusal.
        boolean taken = machine.taken();
        Row through = machine.through();
        if (helper != ScreenShows.Helper.CONSOLE) {
            // The verb runs now, through the record the screen is driven through: a stored check that refuses it is
            // asked once again first.
            Microcopy not = ServerScreens.notChoosable(taken || through == null ? server
                : PrivilegedHelperCheck.askedForVerb(through, PrivilegedHelper.Verb.SCREEN_SHOW), taken);
            if (not != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SCREEN_REFUSED, "screen of " + name + " not chosen",
                    not);
            }
        }
        ServerScreens.Chosen before = ServerScreens.chosen(keeper);
        ServerScreens.Read read = ServerScreens.readOf(keeper);
        boolean inPlace = helper == ScreenShows.Helper.PAGE && before.shows().helper() == ScreenShows.Helper.PAGE
            && read != null && read.showing(ScreenShows.Helper.PAGE) && ServerScreenLinks.live(keeper);
        if (helper != ScreenShows.Helper.PAGE) {
            ServerScreenLinks.end(keeper, caller);
        }
        // The browser that shows an outside page itself is out of the open page's reach: it starts on it anew.
        boolean outside = ServerScreens.addressOf(before) != null
            && ServerScreens.askedOf(keeper).answer() == ServerScreens.Answer.PAGE;
        // A choice of the console leaves no record holding one, so the screen may be kept on another record after it.
        Row kept = ServerScreens.store(server, chosen, accountOf(caller));
        if (taken) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_saved_held").withArg("server", name)
                .withArg("shows", chosen.words(name));
        }
        if (ServerScreens.addressOf(chosen) != null) {
            ServerScreens.askNow(kept);
        }
        if (inPlace && !outside) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
                .withArg("shows", chosen.words(name));
        }
        Microcopy shows = chosen.words(name);
        List<String> missing = new ArrayList<>();
        HostShell shell = machine.shell();
        Map<String, Boolean> present = shell == null ? Map.of()
            : ServerProgramCheck.ask(shell, ProgramUses.SERVER_SCREEN.neededOn(kept));
        for (ServerProgram program : ProgramUses.SERVER_SCREEN.neededOn(kept)) {
            if (Boolean.FALSE.equals(present.get(program.command()))) {
                missing.add(program.command());
            }
        }
        if (!missing.isEmpty()) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_programs").withArg("server", name)
                .withArg("shows", shows).withArg("programs", Microcopy.list(missing.stream()
                    .map(Microcopy::literal).toList())).withArg("action", ServerPrograms.INSTALL_ACTION);
        }
        Microcopy refused = ServerScreens.apply(kept);
        if (refused != null) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_waits_helper").withArg("server", name)
                .withArg("shows", shows).withArg("said", refused);
        }
        return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now_shows").withArg("server", name)
            .withArg("shows", shows);
    }

    /**
     * @return the account a chooser acts as, which a later apply makes a page's link as; null for a chooser that owns
     *         no account (its page's link then cannot be made, and the read says so)
     */
    private static @Nullable UUID accountOf(@NonNull AccessContext caller) {
        PrincipalRef own = caller.principal().privateReference();
        return own != null && own.kind().account() ? own.id() : null;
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
        if (chosen.shows() == ScreenShowsKinds.ITSELF) {
            presets.put(ScreenShowsKinds.LOOK, ScreenShowsKinds.lookOf(chosen.value()).spelled());
        }
        return presets;
    }

    /**
     * The Screen tab of a server, in its strip wherever its helper read the screen (connected or not), and reached
     * from its graphics card's row in Devices too; a server whose screen was never read has none.
     */
    public static final class Tab implements RecordTab.Rendered<Row> {

        private static final ConfirmationSpec SHOW = ConfirmationSpec.of(
            HohenheimMicrocopy.HOHENHEIM.of("set_server_screen"), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show"),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_show_lead"), ActionStyle.DEFAULT);

        /** While an app has the card: the choice is saved, and nothing changes on the screen now. */
        private static final ConfirmationSpec SAVE = ConfirmationSpec.of(
            HohenheimMicrocopy.HOHENHEIM.of("set_server_screen"), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_save"),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_save_lead"), ActionStyle.DEFAULT);

        private static final PanelAction<Row> CHOOSE = PanelAction.<Row, Microcopy>places(SET, ActionPlacement.PAGE,
                (request, told) -> CmsActionResult.refreshWithToast(told))
            .confirmation(SHOW)
            .dynamicConfirmation(server -> ServerScreens.taken(server) ? SAVE : SHOW)
            .selectedByRoute(server -> String.valueOf((Object) server.get(HostModel.ID)))
            .build();

        @Override public @NonNull Identifier id() { return HohenheimIds.id("server_screen"); }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_tab"); }
        @Override public @NonNull String slug() { return HohenheimSlugs.Tab.SCREEN; }
        @Override public @NonNull Icon icon() { return Icon.of("display"); }

        @Override
        public boolean visibleFor(@NonNull Row server, @NonNull AccessContext access) {
            return ServerScreens.readOf(server) != null;
        }

        @Override
        public @NonNull List<PanelAction<Row>> actions() {
            return List.of(CHOOSE);
        }

        @Override
        public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
            Conduit conduit = request.conduit();
            String name = ServerScreens.machineOf(server).name();
            Microcopy display = ServerScreens.displayWords(server);
            List<String> takenBy = ServerScreens.takenBy(server);
            Microcopy waits = ServerScreens.notChoosable(server, !takenBy.isEmpty());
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
            Microcopy shows = takenBy.isEmpty()
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_now").withArg("server", name)
                    .withArg("shows", chosen.words(name))
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_held_lead").withArg("server", name)
                    .withArg("app", Microcopy.list(takenBy.stream().map(Microcopy::literal).toList()))
                    .withArg("shows", chosen.words(name));
            ServerScreenCard card = new ServerScreenCard(
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_title").withArg("server", name).asString(conduit),
                display == null ? null : display.asString(conduit), shows.asString(conduit),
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
