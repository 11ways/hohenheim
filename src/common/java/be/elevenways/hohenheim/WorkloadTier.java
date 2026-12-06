package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.dry.BlastDrySerializers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Which population a workload on a host belongs to: the declaring home of the host workload-tier vocabulary.
 *
 * AIDEV-NOTE: WorkloadView carries the MEMBER, so no template branches over tier literals; the workloads card's
 * Kind column shows an app's own kind and every other population's label ({@code WorkloadTier.label}).
 * the web boundary as its own name (the static initializer registers the DRY pair and the autoload
 * annotation forces TeaVM to run it), the HostState shape.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@BlastAutoLoad
public enum WorkloadTier {

    INSTANCE("instance", HohenheimMicrocopy.SERVER_OVERVIEW.of("tier_instance")),
    STACK("stack", HohenheimMicrocopy.SERVER_OVERVIEW.of("tier_stack")),
    DATABASE("database", HohenheimMicrocopy.SERVER_OVERVIEW.of("tier_database")),
    DATABASE_ENGINE("database_engine", HohenheimMicrocopy.SERVER_OVERVIEW.of("tier_database_engine"));

    private final String key;
    private final Microcopy label;

    WorkloadTier(@NonNull String key, @NonNull Microcopy label) {
        this.key = key;
        this.label = label;
    }

    /** @return the tier's wire token */
    public @NonNull String key() {
        return this.key;
    }

    /** @return the tier's name in the workloads table */
    public @NonNull Microcopy label() {
        return this.label;
    }

    static {
        BlastDrySerializers.registerNameEnum(WorkloadTier.class);
    }
}
