package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimFigureFunctions;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The registry of the fact types a game package may declare ({@link GameFactType}), and Hohenheim's own: a count with
 * an optional maximum, a text and a list of players.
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
        public @NonNull String said(@NonNull Object value) {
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
        public @NonNull String said(@NonNull Object value) {
            return String.valueOf(value);
        }
    }

    /** A list of names from a structured list (each a name or a map holding {@code name}) or a comma-separated text. */
    private static final class Players implements GameFactType {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("players"); }
        @Override public boolean counts() { return false; }
        @Override public boolean listsPlayers() { return true; }

        @Override
        public @Nullable Object value(@Nullable Object raw, @Nullable Object maximum) {
            List<String> names = new ArrayList<>();
            if (raw instanceof List<?> list) {
                for (Object entry : list) {
                    String name = entry instanceof Map<?, ?> map ? words(map.get("name")) : words(entry);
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

        /** A list says its names joined by commas, an empty one as a dash, so the line says it was read. */
        @Override
        public @NonNull String said(@NonNull Object value) {
            if (!(value instanceof List<?> names)) {
                return String.valueOf(value);
            }
            return names.isEmpty() ? "-" : String.join(", ", names.stream().map(String::valueOf).toList());
        }

        private static void add(@NonNull List<String> names, @Nullable String name) {
            if (name != null && !name.isBlank()) {
                names.add(name.strip());
            }
        }
    }
}
