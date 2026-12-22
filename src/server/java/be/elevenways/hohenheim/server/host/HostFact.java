package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.widget.common.data.UsageData;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * THE vocabulary of measured host facts: every fact a preflight battery stores is one of these, named by the catalog
 * entry {@code fact_<token>} (scope {@code host_check}) and read with its unit.
 *
 * AIDEV-NOTE: the token is the stored key in the host's capabilities and is read back by placement
 * ({@link #MEM_TOTAL}), so a member's token is part of the record format: never rename one. A stored key this build
 * does not declare (an older or newer controller wrote it) keeps its spelling and its raw value.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public enum HostFact {

    DOCKER_VERSION(Unit.TEXT),
    INCUS_VERSION(Unit.TEXT),
    API_VERSION(Unit.TEXT),
    KERNEL_VERSION(Unit.TEXT),
    OS(Unit.TEXT),
    OS_TYPE(Unit.TEXT),
    ARCHITECTURE(Unit.TEXT),
    NCPU(Unit.COUNT),
    /** The host's total memory in BYTES: the denominator of every placement decision on it. */
    MEM_TOTAL(Unit.BYTES),
    /** The memory in BYTES the host's kernel still has available ({@code MemAvailable}, {@link HostReadings}). */
    MEM_AVAILABLE(Unit.BYTES),
    /** The host's swap in BYTES, measured with {@link #MEM_AVAILABLE}; 0 on a host without swap. */
    SWAP_TOTAL(Unit.BYTES),
    /** What is still free in BYTES of that swap. */
    SWAP_FREE(Unit.BYTES),
    /** The size in BYTES of the filesystem holding the host's instance data ({@link HostDisk}). */
    DISK_TOTAL(Unit.BYTES),
    /** What is still free in BYTES on that filesystem, measured with {@link #DISK_TOTAL}. */
    DISK_FREE(Unit.BYTES),
    CGROUP_VERSION(Unit.TEXT),
    CGROUP_DRIVER(Unit.TEXT),
    CONTAINERS(Unit.COUNT),
    CONTAINERS_RUNNING(Unit.COUNT),
    IMAGES(Unit.COUNT),
    NETWORKS(Unit.COUNT),
    /** How many more networks fit in the declared address range ({@code NetworkSubnets}), skipping what is taken. */
    NETWORKS_FREE(Unit.COUNT),
    SERVER_NAME(Unit.TEXT),
    PROJECT(Unit.TEXT),
    DRIVER(Unit.TEXT),
    AUTH(Unit.TEXT),
    STORAGE_POOLS(Unit.TEXT),
    MANAGED_BRIDGE(Unit.TEXT),
    PROBE_IMAGE_FINGERPRINT(Unit.TEXT);

    /** How a fact's stored value reads. */
    public enum Unit {
        TEXT,
        /** A whole count, grouped in the reader's symbols. */
        COUNT,
        /** A byte count, read as a size. */
        BYTES
    }

    private final Unit unit;

    HostFact(Unit unit) {
        this.unit = unit;
    }

    /** @return the stored key */
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public @NonNull Unit unit() {
        return this.unit;
    }

    /** @return the fact's name in words */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.HOST_CHECK.of("fact_" + this.token());
    }

    /**
     * @return the stored value in words the render's reader reads (a size, a grouped count); a value that is not the
     *         unit's whole number reads as stored
     */
    public @NonNull Microcopy valueWords(@Nullable Object stored) {
        if (!(stored instanceof Long || stored instanceof Integer)) {
            return Microcopy.literal(String.valueOf(stored));
        }
        long number = ((Number) stored).longValue();
        return switch (this.unit) {
            case BYTES -> UsageData.sizeOf(number);
            case COUNT -> HohenheimMicrocopy.HOST_CHECK.of("fact_value_count").withArg("value", number);
            case TEXT -> Microcopy.literal(String.valueOf(stored));
        };
    }

    /** @return the member stored under this key, or null for a key this build does not know */
    public static @Nullable HostFact ofToken(@Nullable String token) {
        return StoredEnum.fromStored(values(), HostFact::token, token, "server fact", "a server's facts");
    }
}
