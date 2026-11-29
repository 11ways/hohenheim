package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.GameCardView;
import be.elevenways.hohenheim.instance.GameCommandsView;
import be.elevenways.hohenheim.instance.GamePlayerMenu;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.game.GameInputKind;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.arrange.ArrangedWidget;
import be.elevenways.zenit.widget.common.arrange.WidgetArrangeView;
import be.elevenways.zenit.widget.common.arrange.WidgetArrangement;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A game server's Play tab, its landing: the address players type, its memory, CPU and disk, and its live console with
 * the command line held in view, the log taking the height the window leaves.
 *
 * AIDEV-NOTE: every part is drawn by its one home: the address from the Connect to facts
 * ({@link InstanceOverview#playersAddress}), the gauges from the overview's ({@link InstanceOverview#resourceGauges}),
 * the console from the Console tab's ({@link InstanceConsolePage#liveConsole}), the cards from the app's game package
 * ({@link GamePackages#of}), each a zenit-widget card following the app's ONE figure link, in the order and with the
 * hidden ones a manager chose ({@link InstanceModel#CARD_LAYOUT}, zenit-widget's arrangement). {@link #ARRANGE_PARAM}
 * draws the cards in zenit-widget's arranging mode for whoever may arrange them; the console and the strip stay.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstancePlayPage implements RecordTab.Rendered<Row> {

    /** The query parameter drawing the cards in arranging mode. */
    public static final String ARRANGE_PARAM = "arrange";

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_play"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_PLAY.of("play_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.PLAY; }
    @Override public @NonNull Icon icon() { return Icon.of("gamepad"); }

    /** Only on an app that declares the Play page ({@link InstanceKindFields#PLAY_PAGE}); every other app has none. */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        return InstanceKindFields.opensOnPlay(InstanceModel.settingsOf(record));
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        AccessContext access = request.access();
        int instanceId = instance.get(InstanceModel.ID);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", instance.get(InstanceModel.NAME));
        vars.put("head", this.recordHead(conduit));
        vars.put("address", InstanceOverview.playersAddress(instance, CmsSupport.isDelegatedPanel(conduit)));
        // An application's gauges are its serving release's, the container that runs.
        vars.put("gauges", new WidgetTree(InstanceOverview.playGauges(ApplicationReleases.runtimeRowOf(instance),
            conduit.getLocales(), conduit.getMessageResolver())));
        // The console's output and its command line only where the console operation is offered on this record, the
        // offer its socket admits through (InstanceConsolePage.offers).
        vars.put("console", InstanceOperationHandlers.offered(InstanceOperations.CONSOLE_COMMAND, access, instance)
            ? InstanceConsolePage.liveConsole(request, instance) : null);
        List<ArrangedWidget> cards = packageCards(request, instance);
        WidgetArrangement arrangement = WidgetArrangement.fromStored(instance.get(InstanceModel.CARD_LAYOUT));
        boolean arranges = !cards.isEmpty()
            && InstanceOperationHandlers.offered(InstanceOperations.ARRANGE_CARDS, access, instance);
        String playUrl = CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES, instanceId,
            HohenheimSlugs.Tab.PLAY).toUrl();
        if (arranges && conduit.getQueryParam(ARRANGE_PARAM) != null) {
            vars.put("arrange", WidgetArrangeView.of("hh-play-arrange", CmsRoutes.invoke(request.panelSlug(),
                    HohenheimSlugs.INSTANCES, InstanceOperations.ARRANGE_CARDS.id())
                    .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(instanceId)),
                List.of(new WidgetArrangeView.Carried(ReturnTarget.PARAM, playUrl),
                    new WidgetArrangeView.Carried(CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF)), cards,
                arrangement, playUrl,
                HohenheimMicrocopy.INSTANCE_PLAY.of("arrange_reset"),
                HohenheimMicrocopy.INSTANCE_PLAY.of("arrange_hidden")));
        }
        vars.put("arrangeUrl", arranges ? playUrl + "?" + ARRANGE_PARAM + "=1" : null);
        vars.put("packageCards", new WidgetTree(arrangement.arrange(cards, ArrangedWidget::key).shown().stream()
            .map(ArrangedWidget::widget).toList()));
        // A quick command is a line the running server reads: one not meant to run (stopped, created, going) offers
        // none (board FO134 Play-Stopped), by the same status fact the live figure asks by.
        InstanceStatus status = InstanceStatus.forToken(ApplicationReleases.runtimeRowOf(instance)
            .get(InstanceModel.STATUS));
        vars.put("quickCommands", status != null && status.servable() ? commandsOf(request, instance) : null);
        vars.put("instanceId", instanceId);
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_PLAY, vars);
    }

    /**
     * The package's quick commands, drawn by the console: only where the game action is offered on this record.
     *
     * @return null for an app whose package declares none, or a viewer who may send none
     */
    static @Nullable GameCommandsView commandsOf(@NonNull PanelRequest request, @NonNull Row instance) {
        GamePackage declared = GamePackages.of(instance);
        if (declared == null || declared.commands().isEmpty()
                || !InstanceOperationHandlers.offered(InstanceOperations.GAME_ACTION, request.access(), instance)) {
            return null;
        }
        List<GameCommandsView.Command> commands = new ArrayList<>();
        for (String name : declared.commands()) {
            GamePackage.Action action = declared.actions().get(name);
            Map.Entry<GameInputKind, GamePackage.Input> input = action.inputs().entrySet().stream().findFirst()
                .orElse(null);
            commands.add(new GameCommandsView.Command(name, action.label(), action.confirm(),
                input == null ? null : input.getKey().token(), input == null ? null : input.getValue().label(),
                input != null && input.getValue().optional()));
        }
        return new GameCommandsView(commands, gameActionTarget(request.panelSlug(), instance.get(InstanceModel.ID)),
            CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF, ReturnTarget.PARAM,
            ReturnTarget.capture(request.conduit()));
    }

    /**
     * The cards the app's game package declares, in its order, each seeded from the hub's held figure and keyed by its
     * title; a player's menu only where the game action is offered on this record, and a players card linking the
     * Players tab where the package declares lists.
     *
     * @return none for an app without a package
     */
    static @NonNull List<ArrangedWidget> packageCards(@NonNull PanelRequest request, @NonNull Row instance) {
        GamePackage declared = GamePackages.of(instance);
        if (declared == null) {
            return List.of();
        }
        int instanceId = instance.get(InstanceModel.ID);
        boolean acts = InstanceOperationHandlers.offered(InstanceOperations.GAME_ACTION, request.access(), instance);
        Map<String, Object> seed = InstanceFigures.seedOf(instance);
        String allPlayers = declared.lists().isEmpty() ? null : CmsRoutes.subpage(request.panelSlug(),
            HohenheimSlugs.INSTANCES, instanceId, HohenheimSlugs.Tab.PLAYERS).toUrl();
        List<ArrangedWidget> cards = new ArrayList<>();
        for (GamePackage.Card card : declared.cards()) {
            String count = null;
            String players = null;
            List<GameCardView.Fact> facts = new ArrayList<>();
            for (String name : card.facts()) {
                GamePackage.Fact fact = declared.facts().get(name);
                if (players == null && fact.type().listsPlayers()) {
                    players = name;
                } else if (count == null && players != null && fact.type().counts()) {
                    count = name;
                } else {
                    facts.add(new GameCardView.Fact(name, fact.label()));
                }
            }
            GamePlayerMenu menu = acts && !card.actions().isEmpty() ? menuOf(request, instanceId, declared,
                card.actions()) : null;
            cards.add(new ArrangedWidget(card.title(), card.title(), new WidgetInstance(card.widget(), Map.of())
                .withData(new GameCardView(instanceId, seed, card.title(), count, players, facts, menu,
                    players == null ? null : allPlayers))));
        }
        return cards;
    }

    /** @return the menu offering these actions of the package, each posting the app's placed game action */
    static @NonNull GamePlayerMenu menuOf(@NonNull PanelRequest request, int instanceId,
                                          @NonNull GamePackage declared, @NonNull List<String> actionNames) {
        List<GameCardView.Action> actions = new ArrayList<>();
        for (String name : actionNames) {
            GamePackage.Action action = declared.actions().get(name);
            actions.add(new GameCardView.Action(name, action.label(), action.confirm()));
        }
        return new GamePlayerMenu(actions, gameActionTarget(request.panelSlug(), instanceId), CmsConfirmation.FIELD,
            CmsConfirmation.PLAIN_PROOF, ReturnTarget.PARAM, ReturnTarget.capture(request.conduit()));
    }

    /** @return the app's placed game action's invoke on this panel, which every action of its package posts to */
    static @NonNull RouteTarget gameActionTarget(@NonNull String panelSlug, int instanceId) {
        return CmsRoutes.invoke(panelSlug, HohenheimSlugs.INSTANCES, InstanceOperations.GAME_ACTION.id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(instanceId));
    }
}
