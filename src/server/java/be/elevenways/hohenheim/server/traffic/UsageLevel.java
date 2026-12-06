package be.elevenways.hohenheim.server.traffic;

import be.elevenways.protoblast.common.value.Decimal;
import be.elevenways.protoblast.common.value.Rounding;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * THE levels Hohenheim keeps of what a server, an app or a filesystem is doing, each a level of the traffic store
 * (TrafficLevel) under its storage key, with the unit a reader says it in.
 *
 * AIDEV-NOTE: the key is the stored name in the servers' and apps' stores: never rename one. Processor use is kept as
 * cores busy on average (2.5 is two and a half cores' worth), for a server and an app alike, so an app's share of its
 * server is its cores over the server's and the apps of a server add up against it.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum UsageLevel implements StorageKeyed {

    PROCESSOR("processor", Unit.CORES),
    /** The 5-minute load average: kept, never drawn. */
    LOAD("load", Unit.LOAD),
    /** The share of the minute work stood waiting for a disk. */
    WAITING_DISK("waiting_disk", Unit.SHARE),
    /** The share of the minute work stood waiting for memory. */
    WAITING_MEMORY("waiting_memory", Unit.SHARE),
    MEMORY_USED("memory_used", Unit.BYTES),
    /** The part of what is free that is disk cache. */
    MEMORY_CACHE("memory_cache", Unit.BYTES),
    SWAP_USED("swap_used", Unit.BYTES),
    /** The processor's own sensor. */
    TEMPERATURE("temperature", Unit.CELSIUS),
    /** A filesystem's bytes in use. */
    DISK_USED("used", Unit.BYTES),
    /** A filesystem's size. */
    DISK_SIZE("size", Unit.BYTES);

    /**
     * How a level reads, and the precision it is shown at: THE one place a level's value is rounded for a reader.
     *
     * AIDEV-NOTE: kept levels stay doubles (averages of readings); only what a reader sees is rounded, half up, as a
     * Decimal, so no float noise ("7.000000000000001") reaches a tool or a read line. A share is shown in percent.
     */
    public enum Unit {
        CORES(2, 1),
        LOAD(2, 1),
        /** A share from 0 to 1, shown in percent. */
        SHARE(1, 100),
        BYTES(0, 1),
        CELSIUS(1, 1);

        private final int fraction;
        private final int factor;

        Unit(int fraction, int factor) {
            this.fraction = fraction;
            this.factor = factor;
        }

        /** @return the value as a reader is shown it: in this unit, rounded half up to its fraction digits */
        public @NonNull Decimal shown(double value) {
            return Decimal.fromDouble(value * this.factor).rounded(this.fraction, Rounding.HALF_UP)
                .stripTrailingZeros();
        }
    }

    private final @NonNull String key;
    private final @NonNull Unit unit;

    UsageLevel(@NonNull String key, @NonNull Unit unit) {
        this.key = key;
        this.unit = unit;
    }

    @Override
    public @NonNull String storageKey() {
        return this.key;
    }

    public @NonNull Unit unit() {
        return this.unit;
    }
}
