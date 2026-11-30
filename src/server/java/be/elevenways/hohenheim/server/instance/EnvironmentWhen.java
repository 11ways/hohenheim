package be.elevenways.hohenheim.server.instance;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * A condition a game package puts on the environment an app starts with ({@code "when"}): per environment name, the
 * values one of which it must hold.
 *
 * @param values per environment name, the values one of which it must hold; empty for always
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record EnvironmentWhen(@NonNull Map<String, List<String>> values) {

    /** The condition that always holds. */
    public static final EnvironmentWhen ALWAYS = new EnvironmentWhen(Map.of());

    public EnvironmentWhen {
        values = Map.copyOf(values);
    }

    /** @return whether the environment holds what this condition names */
    public boolean holdsFor(@NonNull Map<String, String> environment) {
        for (Map.Entry<String, List<String>> each : this.values.entrySet()) {
            String held = environment.get(each.getKey());
            if (held == null || !each.getValue().contains(held)) {
                return false;
            }
        }
        return true;
    }
}
