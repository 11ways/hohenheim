package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.game.GameInputKind;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a read of a game app says beyond its form: each action its package declares with what it asks, so a tool knows
 * what to send, and the figures its server last told, read from the live figures' hub: each fact's value, or why it
 * was not told (the port its ask asks on, its host port, what came back), so a silent server says what to look at.
 *
 * AIDEV-NOTE: the figures are the hub's ({@link InstanceFigures#told}): a read joins the one asking per app, so reading
 * never asks a server more often than a page watching it does.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GameReads {

    /** The read line naming one action. */
    static final String ACTION_LINE = "game_action";

    /** The read line saying whether the server answers. */
    static final String STATE_LINE = "game_state";

    private GameReads() {
    }

    /** @return per app key, its actions and its figures in the reader's words; an app without a package has none */
    public static @NonNull Map<String, List<RecordReadLines.Line>> lines(@NonNull Collection<String> keys,
                                                                        @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) return lines;
        List<Row> rows = Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(ids)).all();
        Map<Integer, GamePackage> packages = GamePackages.of(rows);
        List<Row> packaged = rows.stream().filter(row -> packages.get((Integer) row.get(InstanceModel.ID)) != null)
            .toList();
        if (packaged.isEmpty()) return lines;
        Map<Integer, InstanceFigures.Figure> told = InstanceFigures.told(packaged);
        for (Row row : packaged) {
            int id = row.get(InstanceModel.ID);
            lines.put(String.valueOf(id), linesOf(packages.get(id), told.get(id), access));
        }
        return lines;
    }

    /**
     * One app's read lines: each action its package declares, the state its server last told and each fact's value
     * or why it is untold; a reason the state line already says (an owed deploy) is said there once, never again on
     * each fact it silences (R5: one sentence four times).
     *
     * @param figure what its server last told, null while nothing was asked
     */
    public static @NonNull List<RecordReadLines.Line> linesOf(@NonNull GamePackage declared,
                                                              InstanceFigures.@Nullable Figure figure,
                                                              @NonNull AccessContext access) {
        List<RecordReadLines.Line> said = new ArrayList<>();
        for (GamePackage.Action action : declared.actions().values()) said.add(actionLine(action));
        String state = stateSaid(figure, access);
        said.add(new RecordReadLines.Line(STATE_LINE, state));
        if (figure != null) {
            for (GamePackage.Fact fact : declared.facts().values()) {
                Object value = figure.state() == LiveFigureState.ANSWERING ? figure.facts().get(fact.name()) : null;
                InstanceFigures.Untold untold = figure.untold().get(fact.name());
                if (value != null) {
                    said.add(new RecordReadLines.Line(fact.name(), saidValue(fact, value, figure, access)));
                } else if (untold != null) {
                    String why = access.text(untold.words());
                    if (!why.equals(state)) said.add(new RecordReadLines.Line(fact.name(), why));
                }
            }
        }
        return said;
    }

    /**
     * A fact's value as a read says it: a list cut at its bound names its first ones and how many more there are
     * ({@link InstanceFigures.Figure#more}), in the words a list of names says that with (R6: 500 of 990 whitelisted
     * names read as the whole list).
     */
    private static @NonNull String saidValue(GamePackage.@NonNull Fact fact, @NonNull Object value,
                                             InstanceFigures.@NonNull Figure figure, @NonNull AccessContext access) {
        Microcopy more = figure.more(fact.name());
        if (more == null || !(value instanceof List<?> names)) {
            return fact.type().said(value, access);
        }
        List<Microcopy> items = new ArrayList<>();
        for (Object name : names) items.add(Microcopy.literal(String.valueOf(name)));
        items.add(more);
        return access.text(Microcopy.list(items));
    }

    /**
     * The state line: the figure's state, unless an ask went unanswered because the app owes a deploy, which the
     * state then says in that reason's words, so it never reads "answering" beside facts saying nothing answered (R6:
     * a moved status port, its other ask still answering).
     *
     * @return the state's token, or the owed deploy's reason in the reader's words
     */
    private static @NonNull String stateSaid(InstanceFigures.@Nullable Figure figure, @NonNull AccessContext access) {
        if (figure == null) return LiveFigureState.SILENT.token();
        for (InstanceFigures.Untold untold : figure.untold().values()) {
            if (untold.why() == InstanceFigures.Why.DEPLOY_OWED) return access.text(untold.words());
        }
        return figure.state().token();
    }

    /** @return {@code key (player, text optional; destroys): label} */
    private static RecordReadLines.@NonNull Line actionLine(GamePackage.@NonNull Action action) {
        List<String> asks = new ArrayList<>();
        for (Map.Entry<GameInputKind, GamePackage.Input> input : action.inputs().entrySet()) {
            asks.add(input.getKey().token() + (input.getValue().optional() ? " optional" : ""));
        }
        StringBuilder line = new StringBuilder(action.name());
        if (!asks.isEmpty() || action.confirm()) {
            line.append(" (").append(String.join(", ", asks));
            if (action.confirm()) line.append(asks.isEmpty() ? "" : "; ").append("destroys");
            line.append(')');
        }
        return new RecordReadLines.Line(ACTION_LINE, line.append(": ").append(action.label()).toString());
    }
}
