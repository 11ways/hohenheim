package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.GamePageView;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.game.GameInputKind;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A template's Game page tab: its game package read to an operator (how it asks, the facts it tells, the actions it
 * takes, the cards it shows), the document itself, and the template's export, which carries it.
 *
 * AIDEV-NOTE: read only; the package is written as the template's settings field ({@link GamePackages#SETTING}),
 * whose validator refuses a malformed document at save, naming the line.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TemplateGamePage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("template_game_page"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_tab"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.GAME_PAGE; }
    @Override public @NonNull Icon icon() { return Icon.of("gamepad"); }

    /** Only on a template that carries a game package. */
    @Override
    public boolean visibleFor(@NonNull Row template, @NonNull AccessContext access) {
        return GamePackages.ofTemplate(template) != null;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row template) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", template.get(InstanceTemplateModel.NAME));
        vars.put("head", this.recordHead(request.conduit()));
        GamePackage declared = GamePackages.ofTemplate(template);
        vars.put("page", declared == null ? null : viewOf(template, declared));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_TEMPLATE_GAME_PAGE, vars);
    }

    private static @NonNull GamePageView viewOf(@NonNull Row template, @NonNull GamePackage declared) {
        int templateId = template.get(InstanceTemplateModel.ID);
        long apps = Models.get(InstanceModel.class).find().where(InstanceModel.TEMPLATE_ID.eq(templateId)).count();
        GamePackage.Basis basis = declared.basis();
        List<GamePageView.Line> asks = new ArrayList<>();
        for (GamePackage.Ask ask : declared.asks().values()) {
            asks.add(new GamePageView.Line(ask.protocol().label(), ask.protocol().says(ask),
                markOf(basis, "asks", ask.name())));
        }
        List<GamePageView.Line> facts = new ArrayList<>();
        for (GamePackage.Fact fact : declared.facts().values()) {
            Microcopy protocol = declared.asks().get(fact.ask()).protocol().label();
            facts.add(new GamePageView.Line(Microcopy.literal(fact.label()), fact.send() == null
                ? HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_asked").withArg("ask", protocol)
                : HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_asked_line").withArg("ask", protocol)
                    .withArg("line", fact.send()), markOf(basis, "facts", fact.name())));
        }
        List<GamePageView.ActionLine> actions = new ArrayList<>();
        for (GamePackage.Action action : declared.actions().values()) {
            List<String> asked = new ArrayList<>();
            for (Map.Entry<GameInputKind, GamePackage.Input> input : action.inputs().entrySet()) {
                asked.add(input.getValue().label());
            }
            actions.add(new GamePageView.ActionLine(action.label(), action.send(),
                Microcopy.literal(String.join(", ", asked)), HohenheimMicrocopy.CAPABILITY.of(action.right()),
                markOf(basis, "actions", action.name())));
        }
        List<GamePageView.Line> cards = new ArrayList<>();
        for (GamePackage.Card card : declared.cards()) {
            List<String> shows = new ArrayList<>();
            card.facts().forEach(name -> shows.add(declared.facts().get(name).label()));
            card.actions().forEach(name -> shows.add(declared.actions().get(name).label()));
            cards.add(new GamePageView.Line(Microcopy.literal(card.title()),
                Microcopy.literal(String.join(", ", shows)), markOf(basis, "cards", card.title())));
        }
        if (!declared.commands().isEmpty()) {
            // The quick commands Play draws by the console, each with the line it sends; marked when the package adds
            // any over the one it builds on.
            List<String> commands = new ArrayList<>();
            boolean added = false;
            for (String name : declared.commands()) {
                commands.add(declared.actions().get(name).label());
                added |= markOf(basis, "commands", name) != null;
            }
            cards.add(new GamePageView.Line(HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_commands"),
                Microcopy.literal(String.join(", ", commands)),
                added ? HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_added") : null));
        }
        Microcopy buildsOn = basis == null ? null : HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_builds_on")
            .withArg("parent", basis.parent()).withArg("name", basis.parentName());
        return new GamePageView(HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_lead")
                .withArg("name", declared.name()).withArg("apps", apps), buildsOn,
            declared.text(), asks, facts, actions, cards);
    }

    /** @return the words marking one entry of a package building on another, null for none */
    private static @Nullable Microcopy markOf(GamePackage.@Nullable Basis basis, @NonNull String section,
                                              @NonNull String name) {
        GamePackage.Mark mark = basis == null ? null : basis.markOf(section, name);
        if (mark == null) {
            return null;
        }
        return switch (mark) {
            case ADDED -> HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_added");
            case CHANGED -> HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_changed");
        };
    }
}
