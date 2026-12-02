package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimFigureFunctions;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.time.DurationText;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * The registry of the fact types a game package may declare ({@link GameFactType}), and Hohenheim's own: a count with
 * an optional maximum, a text, a list of players, the players who are operators, how long each player has been
 * online, and a switch that is on or off.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class GameFactTypes {

    public static final Registry<GameFactType> REGISTRY = Registry.autoLoaded(HohenheimIds.id("game_fact_type"));

    /** A whole number, with the most it can be when the answer says it. */
    public static final GameFactType COUNT = register(new Count());

    /** A text, as the server says it. */
    public static final GameFactType TEXT = register(new Text());

    /** The names of the players online. */
    public static final GameFactType PLAYERS = register(new Players());

    /** The names of the players who are operators of the game, marked on their rows of the Players tab. */
    public static final GameFactType OPERATORS = register(new Operators());

    /** How long each player has been online, in seconds, a column of the Players tab. */
    public static final GameFactType ONLINE_TIMES = register(new OnlineTimes());

    /** A setting of the server that is on or off, the state a list's switch stands in. */
    public static final GameFactType SWITCH = register(new Switch());

    /**
     * The most names a list fact keeps, whatever the server says: a round cuts a longer list to its first ones and
     * keeps how many there were (InstanceFigures.Figure#cut), so a read says the rest is there.
     */
    public static final int MAX_PLAYERS = 500;

    private GameFactTypes() {
    }

    private static @NonNull GameFactType register(@NonNull GameFactType type) {
        REGISTRY.add(type.id(), GameFactTypes.class, type);
        return type;
    }

    /** @return the registered types a Players tab row shows a column of, by id: one column each */
    public static @NonNull List<GameFactType> playerColumns() {
        return REGISTRY.ids().stream().map(REGISTRY::get).filter(Objects::nonNull)
            .filter(type -> type.playerColumn() != null)
            .sorted(Comparator.comparing((GameFactType type) -> type.id().toString())).toList();
    }

    /** @return the Players tab column name of a type that has one: its id, spelled as a column name */
    public static @NonNull String columnOf(@NonNull GameFactType type) {
        return "fact_" + type.id().toString().replaceAll("[^A-Za-z0-9]+", "_");
    }

    /** @return the number as a count: negative as 0, unreadable as null, past {@link Integer#MAX_VALUE} as that */
    static @Nullable Integer count(@Nullable Object raw) {
        double value;
        if (raw instanceof Number number) {
            value = number.doubleValue();
        } else if (raw instanceof String text) {
            try {
                value = Double.parseDouble(text.trim());
            } catch (NumberFormatException notANumber) {
                return null;
            }
        } else {
            return null;
        }
        if (Double.isNaN(value)) {
            return null;
        }
        if (value <= 0) {
            return 0;
        }
        return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /** @return the words a value says: a text as it is, a chat-style map by its text and extra parts */
    static @Nullable String words(@Nullable Object raw) {
        if (raw instanceof String text) {
            return text.strip();
        }
        if (raw instanceof Number || raw instanceof Boolean) {
            return String.valueOf(raw);
        }
        if (raw instanceof Map<?, ?> map) {
            StringBuilder words = new StringBuilder();
            if (map.get("text") instanceof String text) {
                words.append(text);
            }
            if (map.get("extra") instanceof List<?> extra) {
                for (Object part : extra) {
                    String more = words(part);
                    if (more != null) {
                        words.append(more);
                    }
                }
            }
            return words.toString().strip();
        }
        return null;
    }

    /**
     * @return names from a structured list (each a name or a map holding {@code name}), an {@code each} pattern's
     *         finds (each its first group) or a comma-separated text; null for anything else
     */
    static @Nullable List<String> names(@Nullable Object raw) {
        List<String> names = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object entry : list) {
                String name = entry instanceof Map<?, ?> map ? words(map.get("name"))
                    : entry instanceof List<?> groups ? (groups.isEmpty() ? null : words(groups.getFirst()))
                    : words(entry);
                add(names, name);
            }
        } else if (raw instanceof String text) {
            for (String name : text.split(",")) {
                add(names, name);
            }
        } else {
            return null;
        }
        return names;
    }

    private static void add(@NonNull List<String> names, @Nullable String name) {
        if (name != null && !name.isBlank()) {
            names.add(name.strip());
        }
    }

    /** A list says its names joined by commas, an empty one as a dash, so the line says it was read. */
    private static @NonNull String namesSaid(@NonNull Object value) {
        if (!(value instanceof List<?> names)) {
            return String.valueOf(value);
        }
        return names.isEmpty() ? "-" : String.join(", ", names.stream().map(String::valueOf).toList());
    }

    /**
     * @return a length of time as a server says it, in whole seconds: bare seconds ({@code 312}), {@code m:ss} or
     *         {@code h:mm:ss} ({@code 05:12}, as a Source server's status says it), or a length with units; null when
     *         it reads as none
     */
    static @Nullable Long seconds(@Nullable Object raw) {
        if (raw instanceof Number number) {
            return number.longValue() < 0 ? null : number.longValue();
        }
        String text = words(raw);
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            if (text.chars().allMatch(Character::isDigit)) {
                return Long.parseLong(text);
            }
            return text.contains(":") ? DurationText.parseTrackSeconds(text) : DurationText.parseSeconds(text);
        } catch (IllegalArgumentException | ArithmeticException unreadable) {
            return null;
        }
    }

    private static final class Count implements GameFactType {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("count"); }
        @Override public boolean counts() { return true; }
        @Override public boolean listsPlayers() { return false; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            Integer count = count(raw);
            if (count == null) {
                return null;
            }
            Map<String, Object> value = new LinkedHashMap<>();
            value.put(HohenheimFigureFunctions.COUNT_KEY, count);
            Integer most = count(maximum);
            if (most != null && most > 0) {
                value.put(HohenheimFigureFunctions.MAXIMUM_KEY, most);
            }
            return value;
        }

        @Override
        public @NonNull String said(@NonNull Object value, @NonNull AccessContext access) {
            if (!(value instanceof Map<?, ?> count)) {
                return String.valueOf(value);
            }
            Object most = count.get(HohenheimFigureFunctions.MAXIMUM_KEY);
            return count.get(HohenheimFigureFunctions.COUNT_KEY) + (most == null ? "" : "/" + most);
        }
    }

    private static final class Text implements GameFactType {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("text"); }
        @Override public boolean counts() { return false; }
        @Override public boolean listsPlayers() { return false; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            String words = words(raw);
            return words == null || words.isEmpty() ? null : words;
        }

        @Override
        public @NonNull String said(@NonNull Object value, @NonNull AccessContext access) {
            return String.valueOf(value);
        }
    }

    /** A list of names from a structured list, an {@code each} pattern's finds or a comma-separated text. */
    private static class Players implements GameFactType {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("players"); }
        @Override public boolean counts() { return false; }
        @Override public boolean listsPlayers() { return true; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            return names(raw);
        }

        @Override
        public @NonNull String said(@NonNull Object value, @NonNull AccessContext access) {
            return namesSaid(value);
        }
    }

    /** The players who are operators: names as a players fact reads them, each row naming one marked so. */
    private static final class Operators extends Players {

        private static final PlayerColumn COLUMN = new PlayerColumn(
            HohenheimMicrocopy.INSTANCE_PLAY.of("game_operator"), false, true);

        @Override public @NonNull Identifier id() { return HohenheimIds.id("operators"); }
        @Override public @NonNull PlayerColumn playerColumn() { return COLUMN; }

        @Override
        public @Nullable Microcopy cellOf(@NonNull Object value, @NonNull String player) {
            return value instanceof List<?> names && names.contains(player)
                ? HohenheimMicrocopy.INSTANCE_PLAY.of("game_operator") : null;
        }
    }

    /**
     * How long each player has been online, {@code {name: seconds}} in the order the server said them: read from an
     * {@code each} pattern whose first group is the name and second the time, or a structured map of name to time.
     * A player whose time reads as none is left out, never given one.
     */
    private static final class OnlineTimes implements GameFactType {

        private static final PlayerColumn COLUMN = new PlayerColumn(
            HohenheimMicrocopy.INSTANCE_PLAY.of("game_column_online_for"), true, false);

        @Override public @NonNull Identifier id() { return HohenheimIds.id("online_times"); }
        @Override public boolean counts() { return false; }
        @Override public boolean listsPlayers() { return false; }
        @Override public boolean readsEach() { return true; }
        @Override public boolean drawnOnCards() { return false; }
        @Override public @NonNull PlayerColumn playerColumn() { return COLUMN; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            Map<String, Object> times = new LinkedHashMap<>();
            if (raw instanceof List<?> finds) {
                for (Object find : finds) {
                    if (find instanceof List<?> groups && groups.size() >= 2) {
                        put(times, words(groups.get(0)), seconds(groups.get(1)));
                    }
                }
            } else if (raw instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    put(times, words(entry.getKey()), seconds(entry.getValue()));
                }
            } else {
                return null;
            }
            return times;
        }

        private static void put(@NonNull Map<String, Object> times, @Nullable String name, @Nullable Long seconds) {
            if (name != null && !name.isBlank() && seconds != null && times.size() < MAX_PLAYERS) {
                times.putIfAbsent(name.strip(), seconds);
            }
        }

        @Override
        public @Nullable Microcopy cellOf(@NonNull Object value, @NonNull String player) {
            return value instanceof Map<?, ?> times && times.get(player) instanceof Number seconds
                ? HohenheimMicrocopy.INSTANCE_PLAY.of("game_online_for")
                    .withArg("for", Duration.ofSeconds(seconds.longValue()))
                : null;
        }

        /** Each player with their time, in the reader's words ("skerit 2h14m"), an empty one as a dash. */
        @Override
        public @NonNull String said(@NonNull Object value, @NonNull AccessContext access) {
            if (!(value instanceof Map<?, ?> times)) {
                return String.valueOf(value);
            }
            List<String> said = new ArrayList<>();
            for (Object player : times.keySet()) {
                Microcopy time = this.cellOf(value, String.valueOf(player));
                if (time != null) {
                    said.add(player + " " + access.text(time));
                }
            }
            return said.isEmpty() ? "-" : String.join(", ", said);
        }
    }

    /** On or off, as a server or its file says it: true, on, yes, 1 or enabled, and their opposites. */
    private static final class Switch implements GameFactType {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("switch"); }
        @Override public boolean counts() { return false; }
        @Override public boolean listsPlayers() { return false; }
        @Override public boolean switches() { return true; }
        @Override public boolean drawnOnCards() { return false; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            String words = words(raw);
            if (words == null) {
                return null;
            }
            return switch (words.toLowerCase(Locale.ROOT)) {
                case "true", "on", "yes", "1", "enabled" -> Boolean.TRUE;
                case "false", "off", "no", "0", "disabled" -> Boolean.FALSE;
                default -> null;
            };
        }

        @Override
        public @NonNull String said(@NonNull Object value, @NonNull AccessContext access) {
            return Boolean.TRUE.equals(value) ? "on" : "off";
        }
    }
}
