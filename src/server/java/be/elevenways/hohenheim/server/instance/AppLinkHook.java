package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * Joins an app to the link network of every app link it is a side of before it starts, so the name it reaches the
 * other app by, or is reached by, answers from its first moment.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class AppLinkHook implements InstancePreStartHook {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("app_links");
    }

    /** After the database links' 210 and 220; no order between them matters. */
    @Override
    public int weight() {
        return 230;
    }

    @Override
    public void beforeStart(InstanceService.@NonNull Resolved resolved, int instanceId) throws IOException {
        AppLinks.joinBeforeStart(resolved);
    }
}
