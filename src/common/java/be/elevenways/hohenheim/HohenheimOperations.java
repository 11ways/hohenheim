package be.elevenways.hohenheim;

import be.elevenways.zenit.common.operation.Operation;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Starts the declaration of a Hohenheim operation worded by its id path.
 *
 * AIDEV-NOTE: the framework home of this is zenit's Operation.declare taking the declaring module's microcopy scope;
 * until it lands there, a Hohenheim declaration whose label and description are keyed by its own id starts here.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HohenheimOperations {

    private HohenheimOperations() {
    }

    /**
     * @return the declaration of {@code id}, labelled by the key {@code id} and described by {@code id_description},
     *         both in Hohenheim's own scope
     */
    public static Operation.@NonNull Builder<Void, Void, Void> worded(@NonNull String id) {
        return Operation.declare(HohenheimIds.id(id))
            .label(HohenheimMicrocopy.HOHENHEIM.of(id))
            .description(HohenheimMicrocopy.HOHENHEIM.of(id + "_description"));
    }
}
