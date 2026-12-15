package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What must let go of a pool's place before the pool's filesystem is unmounted there: a share or an export served
 * from it is withdrawn first (design D2), so nothing that serves it is left on an empty mount point; and what takes it
 * back once the pool is mounted there again.
 *
 * AIDEV-NOTE: the serving module registers its hooks here (ServedFolders). A hook that throws before the unmount stops
 * it, which then waits for the next look; one that throws after the mount is logged and the pool stays open.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface DiskPoolUnmountHook {

    /** Every hook, by its id. */
    Registry<DiskPoolUnmountHook> REGISTRY = Registry.autoLoaded(HohenheimIds.id("disk_pool_unmount_hook"));

    /** @return its id */
    @NonNull Identifier id();

    /** Lets go of what this hook serves from the pool's place {@code mount}, before the pool unmounts it. */
    void beforeUnmount(@NonNull Row server, @NonNull Row pool, @NonNull String mount);

    /** Takes back what this hook serves from the pool's place {@code mount}, once the pool is mounted there again. */
    default void afterMount(@NonNull Row server, @NonNull Row pool, @NonNull String mount) {
    }

    /** Calls every registered hook for the pool's place, in their registry's order. */
    static void runBefore(@NonNull Row server, @NonNull Row pool, @NonNull String mount) {
        for (DiskPoolUnmountHook hook : REGISTRY) {
            hook.beforeUnmount(server, pool, mount);
        }
    }

    /** Calls every registered hook once the pool's place is mounted again, a hook's failure logged and passed. */
    static void runAfterMount(@NonNull Row server, @NonNull Row pool, @NonNull String mount) {
        for (DiskPoolUnmountHook hook : REGISTRY) {
            try {
                hook.afterMount(server, pool, mount);
            } catch (RuntimeException failed) {
                Blast.log("POOLS: what", hook.id(), "serves from", mount, "was not taken back -", failed.getMessage());
            }
        }
    }
}
