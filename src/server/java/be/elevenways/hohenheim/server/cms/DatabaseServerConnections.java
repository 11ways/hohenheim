package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.EngineConnections;
import be.elevenways.hohenheim.server.database.EngineConnections.Held;
import be.elevenways.hohenheim.server.database.EngineConnections.Reading;
import be.elevenways.hohenheim.server.database.EngineConnections.State;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * How a database server's connections are said ({@link EngineConnections}): the card on its page, the lines of its
 * read and what a change of the number answers. To administrators alone, as who holds them names every project's apps.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class DatabaseServerConnections {

    /** The name of the connections line in a database server's read. */
    static final String LINE = "connections";

    /** The name of the line of the memory it keeps its data in. */
    static final String CACHE_LINE = "memory for data";

    private DatabaseServerConnections() {
    }

    /** The server's front door, its connections; absent for an engine without them and for another reader. */
    static @NonNull RecordOverview<Row> tab() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.DATABASE_ENGINE.of("connections"))
            .withoutFields()
            .widgets(DatabaseServerConnections::widgets)
            .visibleWhen((engine, access) -> HohenheimAccess.isAdmin(access)
                && EngineConnections.stateOf(engine) != null);
    }

    private static @NonNull WidgetTree widgets(@NonNull Row engine, @NonNull AccessContext access) {
        List<WidgetInstance> cards = new ArrayList<>();
        State state = HohenheimAccess.isAdmin(access) ? EngineConnections.stateOf(engine) : null;
        if (state != null) {
            cards.add(CardWidget.ofFacts(HohenheimMicrocopy.DATABASE_ENGINE.of("connections"),
                facts(engine, state, access.conduit())));
        }
        return new WidgetTree(cards);
    }

    private static @NonNull List<WidgetFact> facts(@NonNull Row engine, @NonNull State state,
                                                   @NonNull Conduit conduit) {
        List<WidgetFact> facts = new ArrayList<>();
        facts.add(fact("connections_in_use", inUse(state), conduit));
        facts.add(fact("connections_limit", limit(state), conduit));
        if (state.waitsForRestart()) {
            facts.add(fact("connections_waits", waits(state), conduit));
        }
        Microcopy beyond = state.beyondMemory();
        if (beyond != null) {
            facts.add(fact("connections_memory", beyond, conduit));
        }
        if (state.cacheMb() != null) {
            facts.add(fact("cache", cache(state), conduit));
            if (state.cacheWaitsForRestart()) {
                facts.add(fact("cache_waits", cacheWaits(state), conduit));
            }
            Microcopy large = state.cacheBeyondMemory();
            if (large != null) {
                facts.add(fact("cache_memory", large, conduit));
            }
        }
        if (state.reading() != null) {
            for (Held held : EngineConnections.holdersOf(engine, state.reading())) {
                facts.add(WidgetFact.of(held.who().asString(conduit), HohenheimMicrocopy.DATABASE_ENGINE
                    .of("connections_held").withArg("count", held.count()).asString(conduit)));
            }
        }
        return facts;
    }

    private static @NonNull WidgetFact fact(@NonNull String label, @NonNull Microcopy value, @NonNull Conduit conduit) {
        return WidgetFact.of(HohenheimMicrocopy.DATABASE_ENGINE.of(label).asString(conduit), value.asString(conduit));
    }

    /** @return how many are in use of those apps may hold, unknown while the server did not answer */
    private static @NonNull Microcopy inUse(@NonNull State state) {
        Reading reading = state.reading();
        return reading == null ? HohenheimMicrocopy.DATABASE_ENGINE.of("connections_unknown")
            : HohenheimMicrocopy.DATABASE_ENGINE.of("connections_in_use_value").withArg("used", reading.used())
                .withArg("ordinary", reading.ordinary());
    }

    /** @return what the running server takes, as it answered, unknown while it did not */
    private static @NonNull Microcopy limit(@NonNull State state) {
        Reading reading = state.reading();
        if (reading == null) {
            return HohenheimMicrocopy.DATABASE_ENGINE.of("connections_unknown");
        }
        return HohenheimMicrocopy.DATABASE_ENGINE.of(reading.reserved() > 0 ? "connections_limit_reserved"
            : "connections_limit_value").withArg("limit", reading.limit()).withArg("reserved", reading.reserved());
    }

    private static @NonNull Microcopy waits(@NonNull State state) {
        return HohenheimMicrocopy.DATABASE_ENGINE.of("connections_waits_value").withArg("declared", state.declared());
    }

    /** @return the memory the running server keeps its data in, as it answered, unknown while it did not */
    private static @NonNull Microcopy cache(@NonNull State state) {
        Integer runs = state.reading() == null ? null : state.reading().cacheMb();
        return runs == null ? HohenheimMicrocopy.DATABASE_ENGINE.of("connections_unknown")
            : HohenheimMicrocopy.DATABASE_ENGINE.of("cache_value").withArg("cache", ByteUnit.MEGABYTE.bytes(runs));
    }

    private static @NonNull Microcopy cacheWaits(@NonNull State state) {
        return HohenheimMicrocopy.DATABASE_ENGINE.of("cache_waits_value")
            .withArg("cache", ByteUnit.MEGABYTE.bytes(state.cacheMb()));
    }

    /** @return a read's lines about a server's connections; none for an engine without them or another reader */
    static @NonNull List<RecordReadLines.Line> lines(@NonNull Row engine, @NonNull AccessContext access) {
        State state = HohenheimAccess.isAdmin(access) ? EngineConnections.stateOf(engine) : null;
        if (state == null) {
            return List.of();
        }
        List<RecordReadLines.Line> lines = new ArrayList<>();
        Reading reading = state.reading();
        List<Held> held = reading == null ? List.of() : EngineConnections.holdersOf(engine, reading);
        lines.add(new RecordReadLines.Line(LINE, access.text(reading == null
            ? HohenheimMicrocopy.DATABASE_ENGINE.of("connections_line_unknown").withArg("declared", state.declared())
            : HohenheimMicrocopy.DATABASE_ENGINE.of("connections_line").withArg("used", inUse(state))
                .withArg("limit", limit(state)))));
        if (!held.isEmpty()) {
            lines.add(new RecordReadLines.Line(LINE + " held by", access.text(Microcopy.list(
                held.stream().map(Held::words).toList(), ListStyle.CONJUNCTION))));
        }
        if (state.waitsForRestart()) {
            lines.add(new RecordReadLines.Line(LINE + " set", access.text(waits(state))));
        }
        Microcopy beyond = state.beyondMemory();
        if (beyond != null) {
            lines.add(new RecordReadLines.Line(LINE + " and memory", access.text(beyond)));
        }
        if (state.cacheMb() != null) {
            lines.add(new RecordReadLines.Line(CACHE_LINE, access.text(cache(state))));
            if (state.cacheWaitsForRestart()) {
                lines.add(new RecordReadLines.Line(CACHE_LINE + " set", access.text(cacheWaits(state))));
            }
            Microcopy large = state.cacheBeyondMemory();
            if (large != null) {
                lines.add(new RecordReadLines.Line(CACHE_LINE + " and memory", access.text(large)));
            }
        }
        return lines;
    }

    /** @return what a new server is told of the number it was given; null when its memory carries it */
    static @Nullable Microcopy saidOnCreate(@NonNull Row engine) {
        State state = EngineConnections.stateOf(engine);
        return state == null ? null : state.beyondMemory();
    }

    /** @return what a change of the number or of the memory is told: that it waits, that the memory carries less */
    static @Nullable Microcopy saidOnChange(@NonNull Row engine, @NonNull Set<String> changed) {
        if (changed.contains(DatabaseContainerKind.CACHE_MB.getInputName())
                && !changed.contains(DatabaseContainerKind.CONNECTION_LIMIT.getInputName())
                && !changed.contains(DatabaseEngineModel.MEMORY_LIMIT_MB.getInputName())) {
            State state = EngineConnections.stateOf(engine);
            Microcopy large = state == null ? null : state.cacheBeyondMemory();
            return large == null ? HohenheimMicrocopy.DATABASE_ENGINE.of("connections_saved")
                : HohenheimMicrocopy.DATABASE_ENGINE.of("connections_saved_beyond").withArg("beyond", large);
        }
        boolean number = changed.contains(DatabaseContainerKind.CONNECTION_LIMIT.getInputName());
        boolean memory = changed.contains(DatabaseEngineModel.MEMORY_LIMIT_MB.getInputName());
        State state = number || memory ? EngineConnections.stateOf(engine) : null;
        if (state == null) {
            return null;
        }
        Microcopy beyond = state.beyondMemory();
        if (!number || memory) {
            // A new memory limit makes the server anew, with the number in it.
            return beyond;
        }
        return beyond == null ? HohenheimMicrocopy.DATABASE_ENGINE.of("connections_saved")
            : HohenheimMicrocopy.DATABASE_ENGINE.of("connections_saved_beyond").withArg("beyond", beyond);
    }
}
