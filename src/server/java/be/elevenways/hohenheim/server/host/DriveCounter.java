package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The five SMART attributes of an ATA drive its health is judged by: above zero on 76.7% of failed drives and on 4.2%
 * of working ones in a large fleet (design 2.5, [S46]); every other attribute judges nothing.
 *
 * AIDEV-NOTE: the raw value is read as smartctl's {@code raw.value} (ataprint.cpp, {@code PrintSmartAttribWithThres});
 * a vendor that packs several counters into one raw value (some drives do for 188) reads as one large number, which is
 * why a drive is judged by a counter's RISE since it was first read and never by its size.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum DriveCounter {

    /** Reallocated_Sector_Ct. */
    REALLOCATED(5),

    /** Reported_Uncorrect. */
    REPORTED_UNCORRECTABLE(187),

    /** Command_Timeout. */
    COMMAND_TIMEOUT(188),

    /** Current_Pending_Sector. */
    PENDING(197),

    /** Offline_Uncorrectable. */
    OFFLINE_UNCORRECTABLE(198);

    private final int attribute;

    DriveCounter(int attribute) {
        this.attribute = attribute;
    }

    /** @return the SMART attribute id */
    public int attribute() {
        return this.attribute;
    }

    /** @return what it counts, in words that start a sentence */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_counter_" + this.attribute);
    }

    /** @return the counter an attribute id is, null for one that judges nothing */
    public static @Nullable DriveCounter ofAttribute(int attribute) {
        for (DriveCounter counter : values()) {
            if (counter.attribute == attribute) {
                return counter;
            }
        }
        return null;
    }
}
