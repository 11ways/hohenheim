package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * Joins a recreated workload to every link network its record's rows name (WorkloadLinks), before it starts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class WorkloadLinkHook implements InstancePreStartHook {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("workload_links");
    }

    /** After the Spamservice files' 200, before a served database's rejoin at 220: no order between them matters. */
    @Override
    public int weight() {
        return 210;
    }

    @Override
    public void beforeStart(InstanceService.@NonNull Resolved resolved, int instanceId) throws IOException {
        WorkloadLinks.joinBeforeStart(resolved, instanceId, resolved.spec().handle(), true);
    }
}
