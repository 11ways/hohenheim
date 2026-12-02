package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimFigureFunctions;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.instance.GameCardView;
import be.elevenways.hohenheim.instance.GameListsView;
import be.elevenways.hohenheim.instance.GamePlayerCell;
import be.elevenways.hohenheim.instance.GamePlayerFact;
import be.elevenways.hohenheim.instance.GamePlayerMenu;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.game.GameFactType;
import be.elevenways.hohenheim.server.game.GameFactTypes;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.ChildStorePages;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.http.ReturnTarget;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A game server's Players tab (board FO134 "Players"): the lists its game package declares, drawn by Hohenheim, which
 * knows no game. The main card holds every list that is not set beside it (who is online, who is banned), one at a
 * time through the section's views, with its own search and pager; the card beside it the one list that is (the
 * whitelist), counted under its title, with its own pager. Each row a player with their initials, the columns of the
 * facts its list names per player (how long they are online, whether they are an operator), and the actions their list
 * offers; under the main card's title how many are online or quietly why nobody can be listed, and under each card's
 * title its lists' switches and own fields.
 *
 * AIDEV-NOTE: the rows are no records. They are the names the app's ONE live figure holds (InstanceFigures), paged and
 * searched in memory by the CMS's typed store ({@link StorePages#inMemory}), so opening the tab asks the server
 * nothing: the elements under the cards' titles join the Players tab's figure link, the hub asks the lists' facts in
 * its next round while that link stays, and a round whose lists changed announces {@link InstanceFigures#LISTS_TOPIC},
 * on which the open sections read again. A tab nobody has open costs no read of those facts at all.
 * AIDEV-NOTE: a row's actions are its list's, read with the page (the package, once), and offered only where the game
 * action is (the console right every action of a package answers to); a row opens no page of its own.
 * AIDEV-NOTE: the per-player columns are one per fact TYPE that declares one ({@link GameFactTypes#playerColumns}),
 * headed in Hohenheim's words, so the tab's columns stay fixed whatever the package; a column is hidden on an app
 * whose card's lists name no fact of its type, or whose figure holds no value for it (what the server does not tell is
 * not drawn, never an empty column).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GameListParts {

    private static final StringField PLAYER = StringField.builder("player")
        .label(HohenheimMicrocopy.INSTANCE_PLAY.of("player")).build();
    private static final StringField LIST = StringField.builder("list")
        .label(HohenheimMicrocopy.INSTANCE_PLAY.of("player_list")).build();

    /** The column the row's menu is drawn in, its cell the section's own (it needs the request's return page). */
    private static final String MENU_COLUMN = "menu";

    private static final List<Field<?, ?>> FIELDS = List.of(PLAYER, LIST);

    private static final LiveFeed FEED = LiveFeed.of(AccessContext::actsAsPerson, InstanceFigures.LISTS_TOPIC);

    private GameListParts() {
    }

    /**
     * One row: a player on one of the app's lists.
     *
     * @param actions the actions their list offers them, empty where the viewer may send none
     * @param facts   what the row shows of the player per column ({@link GameFactTypes#columnOf}), only the columns
     *                its list names that say something of them
     */
    public record GameListRow(int instanceId, @NonNull String list, @NonNull String listLabel, @NonNull String player,
                              @NonNull List<GameCardView.Action> actions, @NonNull Map<String, GamePlayerFact> facts) {

        /** @return the row's key, unique within its app */
        public @NonNull String key() {
            return this.list + "/" + this.player;
        }
    }

    private static final SubjectType<GameListRow> ROW = SubjectType.of(HohenheimIds.id("game_player"),
        GameListRow.class, GameListRow::player);

    /** @return the operator's main card entry */
    static @NonNull PanelResource<GameListRow> adminMain() {
        return entry(HohenheimIds.id("game_player"), HohenheimSlugs.GAME_PLAYERS, false);
    }

    /** @return the operator's side card entry */
    static @NonNull PanelResource<GameListRow> adminSide() {
        return entry(HohenheimIds.id("game_player_side"), HohenheimSlugs.GAME_PLAYERS_SIDE, true);
    }

    /** @return the /manage twin's main card entry */
    static @NonNull PanelResource<GameListRow> manageMain() {
        return entry(ManageTwin.id("game_player"), HohenheimSlugs.GAME_PLAYERS, false);
    }

    /** @return the /manage twin's side card entry */
    static @NonNull PanelResource<GameListRow> manageSide() {
        return entry(ManageTwin.id("game_player_side"), HohenheimSlugs.GAME_PLAYERS_SIDE, true);
    }

    /** @return the Players tab: shown only on an app whose package declares lists, its side card only with a side list */
    static @NonNull ChildList<Row> tab() {
        ChildList<Row> tab = ChildList.<Row>sections(HohenheimSlugs.Tab.PLAYERS,
                HohenheimMicrocopy.INSTANCE_PLAY.of("players_tab"), HohenheimSlugs.GAME_PLAYERS,
                HohenheimSlugs.GAME_PLAYERS_SIDE)
            .icon(Icon.of("users"))
            .visibleWhen((instance, access) -> declared(instance) != null)
            .sectionWhen(HohenheimSlugs.GAME_PLAYERS_SIDE, (instance, access) -> sideOf(instance) != null)
            .heading(HohenheimSlugs.GAME_PLAYERS_SIDE, (instance, access) -> {
                GamePackage.PlayerList side = sideOf(instance);
                return side == null ? HohenheimMicrocopy.INSTANCE_PLAY.of("players_tab")
                    : Microcopy.literal(side.label());
            })
            .beside(HohenheimSlugs.GAME_PLAYERS_SIDE)
            .views(HohenheimSlugs.GAME_PLAYERS, LIST.getName(), GameListParts::views)
            .paged(HohenheimSlugs.GAME_PLAYERS_SIDE)
            .countUnderTitle(HohenheimSlugs.GAME_PLAYERS_SIDE, HohenheimMicrocopy.INSTANCE_PLAY.of("players_count"))
            .column(HohenheimSlugs.GAME_PLAYERS, ROW, menuColumn(), GameListParts::menuCell)
            .column(HohenheimSlugs.GAME_PLAYERS_SIDE, ROW, menuColumn(), GameListParts::menuCell)
            .underTitle(HohenheimSlugs.GAME_PLAYERS, (instance, access) -> head(instance, access, false))
            .underTitle(HohenheimSlugs.GAME_PLAYERS_SIDE, (instance, access) -> head(instance, access, true));
        for (GameFactType type : GameFactTypes.playerColumns()) {
            String column = GameFactTypes.columnOf(type);
            tab.hideWhen(HohenheimSlugs.GAME_PLAYERS, (instance, access) -> !drawsColumn(instance, type, false),
                column);
            tab.hideWhen(HohenheimSlugs.GAME_PLAYERS_SIDE, (instance, access) -> !drawsColumn(instance, type, true),
                column);
        }
        return tab;
    }

    /**
     * @return whether a card of the app draws the column of {@code type}: one of its lists names a fact of that type
     *         and the app's held figure holds a value for it
     */
    private static boolean drawsColumn(@NonNull Row instance, @NonNull GameFactType type, boolean side) {
        GamePackage declared = declared(instance);
        Map<?, ?> held = declared == null ? null : heldFacts(instance);
        if (held == null) {
            return false;
        }
        for (GamePackage.PlayerList list : listsOf(declared, side)) {
            for (String fact : list.columns()) {
                if (declared.facts().get(fact).type() == type && held.get(fact) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** @return the facts the app's figure holds while its server answers, null while it holds none */
    private static @Nullable Map<?, ?> heldFacts(@NonNull Row instance) {
        // What the head draws from too: the app's own state while it is not meant to run, else the hub's held figure.
        Map<String, Object> figure = InstanceFigures.seedOf(instance);
        return figure != null && HohenheimFigureFunctions.answering(figure)
            && figure.get(HohenheimFigureFunctions.FACTS_KEY) instanceof Map<?, ?> facts ? facts : null;
    }

    /** @return the main card's views: one per list it holds, in the package's order, under the list's own words */
    private static @NonNull List<ChildList.View> views(@NonNull Row instance, @NonNull AccessContext access) {
        GamePackage declared = declared(instance);
        if (declared == null) {
            return List.of();
        }
        List<ChildList.View> views = new ArrayList<>();
        for (GamePackage.PlayerList list : declared.mainLists()) {
            views.add(new ChildList.View(SlugText.slugify(list.name()), Microcopy.literal(list.label())));
        }
        return views;
    }

    /** @return the package of an app that declares lists, null for any other */
    private static @Nullable GamePackage declared(@NonNull Row instance) {
        GamePackage declared = GamePackages.of(instance);
        return declared == null || declared.lists().isEmpty() ? null : declared;
    }

    private static GamePackage.@Nullable PlayerList sideOf(@NonNull Row instance) {
        GamePackage declared = declared(instance);
        return declared == null ? null : declared.sideList();
    }

    private static @NonNull ColumnSpec menuColumn() {
        return ColumnSpec.virtual(MENU_COLUMN, HohenheimMicrocopy.INSTANCE_PLAY.of("player_menu"))
            .renderer(HohenheimTemplateIds.CELL_GAME_PLAYER_MENU).labelHidden().rowEnd().sortable(false).build();
    }

    private static @Nullable Object menuCell(@NonNull GameListRow row, @NonNull PanelRequest request) {
        GamePlayerMenu menu = row.actions().isEmpty() ? null : new GamePlayerMenu(row.actions(),
            InstancePlayPage.gameActionTarget(request.panelSlug(), row.instanceId()), CmsConfirmation.FIELD,
            CmsConfirmation.PLAIN_PROOF, ReturnTarget.PARAM, ReturnTarget.capture(request.conduit()));
        return new GamePlayerCell(row.player(), menu);
    }

    /**
     * What one card draws under its title: in the main card the count or the quiet state, in each card how many more
     * names a list cut at its bound had ({@link InstanceFigures.Figure#more}, the words a read of it ends with), its
     * lists' switches and their fields; either holds the tab's figure link.
     *
     * @param side whether it is the card beside the main one
     */
    private static @Nullable WidgetTree head(@NonNull Row instance, @NonNull AccessContext access, boolean side) {
        GamePackage declared = declared(instance);
        if (declared == null) {
            return null;
        }
        int instanceId = instance.get(InstanceModel.ID);
        boolean acts = InstanceOperationHandlers.offered(InstanceOperations.GAME_ACTION, access, instance);
        InstanceFigures.Figure shown = InstanceFigures.shownOf(instance);
        List<GameListsView.Toggle> switches = new ArrayList<>();
        List<GameListsView.Add> adds = new ArrayList<>();
        List<String> more = new ArrayList<>();
        for (GamePackage.PlayerList list : listsOf(declared, side)) {
            Microcopy cut = shown == null ? null : shown.more(list.fact());
            if (cut != null) {
                more.add(access.text(cut));
            }
            GamePackage.ListSwitch toggle = list.toggle();
            if (toggle != null) {
                switches.add(new GameListsView.Toggle(list.name(), toggle.fact(),
                    declared.facts().get(toggle.fact()).label(), actionOf(declared, toggle.on()),
                    actionOf(declared, toggle.off()), acts, "hh-game-switch-" + instanceId + "-" + list.name()));
            }
            GamePackage.Action add = !acts || list.add() == null ? null : declared.actions().get(list.add());
            if (add != null) {
                adds.add(new GameListsView.Add(list.name(), list.label(), add.name(), add.label(), add.confirm()));
            }
        }
        String panelSlug = CmsSupport.panelSlug(access.conduit());
        GameListsView view = new GameListsView(instanceId, shown == null ? null : shown.toMap(), !side,
            declared.headline(), switches, adds, more, InstancePlayPage.gameActionTarget(panelSlug, instanceId),
            CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF, ReturnTarget.PARAM,
            ReturnTarget.capture(access.conduit()));
        return new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.GAME_LISTS.id(), Map.of()).withData(view)));
    }

    /** @return the package's action {@code name} as a list draws it */
    private static GameCardView.@NonNull Action actionOf(@NonNull GamePackage declared, @NonNull String name) {
        GamePackage.Action action = declared.actions().get(name);
        return new GameCardView.Action(name, action.label(), action.confirm());
    }

    /** @return the lists one card holds: the side list beside, every other one in the main card */
    private static @NonNull List<GamePackage.PlayerList> listsOf(@NonNull GamePackage declared, boolean side) {
        if (!side) {
            return declared.mainLists();
        }
        return declared.sideList() == null ? List.of() : List.of(declared.sideList());
    }

    private static @NonNull PanelResource<GameListRow> entry(@NonNull Identifier id, @NonNull String slug,
                                                              boolean side) {
        TableSpec<GameListRow> table = table(side);
        StorePages<GameListRow> pages = new StorePages<>() {
            @Override
            public @NonNull List<Field<?, ?>> fields() {
                return FIELDS;
            }

            @Override
            public @NonNull List<String> searchColumns() {
                return List.of(PLAYER.getName());
            }

            /** Outside an app there is nobody to list: the entry is reached only as the Players tab's section. */
            @Override
            public @NonNull RecordPage<GameListRow> page(TableView.@NonNull Applied<GameListRow> applied,
                                                         @NonNull AccessContext access) {
                return this.inMemory(applied, List.of(), GameListParts::cell, access);
            }
        };
        ChildStorePages<GameListRow> under = (parentKey, applied, access) ->
            pages.inMemory(applied, rowsOf(parentKey, side, access), GameListParts::cell, access);
        return PanelResource.builder(id, slug, ROW)
            .label(side ? HohenheimMicrocopy.INSTANCE_PLAY.of("players_side") : HohenheimMicrocopy.INSTANCE_PLAY
                .of("players_tab"))
            .recordLabel(HohenheimMicrocopy.INSTANCE_PLAY.of("player"))
            .icon(Icon.of("users"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .showInNav(false)
            .parent(ResourceParent.<GameListRow>of(HohenheimSlugs.INSTANCES, row -> row.instanceId())
                .tab(HohenheimSlugs.Tab.PLAYERS))
            .reads(ResourceReads.<GameListRow>typed(GameListRow::key)
                // A row opens no page of its own: no key loads one.
                .load((key, access) -> null)
                .values(GameListParts::values)
                .build()
                .title(row -> Microcopy.literal(row.player())))
            .list(ResourceList.store(table, pages, under, FEED)
                .chrome(ListChrome.MINIMAL)
                .search(PLAYER.getName())
                .searchPlaceholder(HohenheimMicrocopy.INSTANCE_PLAY.of("player_search"))
                .emptyDescription(HohenheimMicrocopy.INSTANCE_PLAY.of("players_none_listed"))
                .build())
            .build();
    }

    /**
     * The player with their initials, the list each row is on, which the main card's views narrow by, and one column
     * per fact type a row shows of its player ({@link GameFactTypes#playerColumns}), each hidden on an app that draws
     * none of it ({@link #tab}).
     */
    private static @NonNull TableSpec<GameListRow> table(boolean side) {
        TableSpec.Builder<GameListRow> table = TableSpec.<GameListRow>builder()
            .column(ColumnSpec.fromField(PLAYER).renderer(HohenheimTemplateIds.CELL_GAME_PLAYER).build())
            .column(ColumnSpec.fromField(LIST).hidden().build());
        for (GameFactType type : GameFactTypes.playerColumns()) {
            GameFactType.PlayerColumn drawn = Objects.requireNonNull(type.playerColumn(), "a player column");
            ColumnSpec.Builder column = ColumnSpec.virtual(GameFactTypes.columnOf(type), drawn.header())
                .renderer(HohenheimTemplateIds.CELL_GAME_PLAYER_FACT).sortable(false);
            table.column((drawn.headed() ? column : column.labelHidden()).build());
        }
        return table.filter(FilterSpec.forValues(LIST).uncounted().build()).build();
    }

    private static @Nullable Object cell(@NonNull GameListRow row, @NonNull ColumnSpec column) {
        return values(row).get(column.name());
    }

    private static @NonNull Map<String, Object> values(@NonNull GameListRow row) {
        Map<String, Object> values = new HashMap<>(row.facts());
        values.put(PLAYER.getName(), row.player());
        values.put(LIST.getName(), row.list());
        return values;
    }

    /**
     * The rows of one app's lists for this viewer, from the hub's held figure alone: none while it holds no answer
     * (stopped, silent, or the tab's link not asked yet), and none for an app the viewer may not view.
     */
    private static @NonNull List<GameListRow> rowsOf(@NonNull Object parentKey, boolean side,
                                                      @NonNull AccessContext access) {
        Integer instanceId = parentKey instanceof Integer id ? id : parse(String.valueOf(parentKey));
        if (instanceId == null || !HohenheimAccess.hasInstanceCapability(access, instanceId,
                HohenheimCapabilities.VIEW)) {
            return List.of();
        }
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        GamePackage declared = instance == null ? null : declared(instance);
        // What the head draws from too: the app's own state while it is not meant to run, else the hub's held figure.
        Map<String, Object> figure = instance == null ? null : InstanceFigures.seedOf(instance);
        Object facts = figure == null || !HohenheimFigureFunctions.answering(figure) ? null
            : figure.get(HohenheimFigureFunctions.FACTS_KEY);
        if (declared == null || !(facts instanceof Map<?, ?> held)) {
            return List.of();
        }
        boolean acts = InstanceOperationHandlers.offered(InstanceOperations.GAME_ACTION, access, instance);
        List<GameListRow> rows = new ArrayList<>();
        for (GamePackage.PlayerList list : listsOf(declared, side)) {
            List<GameCardView.Action> actions = new ArrayList<>();
            if (acts) {
                for (String name : list.actions()) {
                    GamePackage.Action action = declared.actions().get(name);
                    actions.add(new GameCardView.Action(name, action.label(), action.confirm()));
                }
            }
            if (held.get(list.fact()) instanceof List<?> names) {
                for (Object name : names) {
                    if (name instanceof String player) {
                        rows.add(new GameListRow(instanceId, list.name(), list.label(), player,
                            List.copyOf(actions), factsOf(declared, list, held, player, access)));
                    }
                }
            }
        }
        return rows;
    }

    /** @return what a row of {@code list} shows of {@code player} per column its list names, in the reader's words */
    private static @NonNull Map<String, GamePlayerFact> factsOf(@NonNull GamePackage declared,
                                                                GamePackage.@NonNull PlayerList list,
                                                                @NonNull Map<?, ?> held, @NonNull String player,
                                                                @NonNull AccessContext access) {
        Map<String, GamePlayerFact> facts = new HashMap<>();
        for (String name : list.columns()) {
            GameFactType type = declared.facts().get(name).type();
            GameFactType.PlayerColumn column = type.playerColumn();
            Object value = held.get(name);
            Microcopy said = column == null || value == null ? null : type.cellOf(value, player);
            if (said != null) {
                facts.put(GameFactTypes.columnOf(type), new GamePlayerFact(access.text(said), column.quiet()));
            }
        }
        return facts;
    }

    private static @Nullable Integer parse(@NonNull String key) {
        try {
            return Integer.valueOf(key);
        } catch (NumberFormatException notAnId) {
            return null;
        }
    }
}
