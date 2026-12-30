package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The five SMART attributes of an ATA drive its health is judged by: above zero on 76.7% of failed drives and on 4.2%
 * of working ones in a large fleet (design 2.5, [S46]); every other attribute judges nothing.
 *
 * AIDEV-NOTE: smartctl's {@code raw.value} is all six raw bytes as one number (ataprint.cpp,
 * {@code PrintSmartAttribWithThres}), and makers pack several counters into them. Read at the source on 2026-12-30:
 * Seagate's "SMART Attribute Specification" (rev. 12/1/2010) keeps the count in raw bytes 1-0 of all five; for 5, 197
 * and 198 bytes 3-2 count since the last reset, for 188 bytes 3-2 the commands over 5 seconds and 5-4 those over 7.5
 * (smartmontools' drive database reads 188 of Seagate drives as {@code raw16}). Of the attributes Seagate packs besides
 * these, 1, 7 and 195 are rates and 190 and 194 temperatures: none of them judges a drive here, and the temperature is
 * smartctl's own reading ({@link DriveTemperature}). Every maker's 5 is {@code raw16(raw16)} to smartmontools, one
 * count and extra words after it. Any other value past {@link #largest} is no count this knows how to read.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum DriveCounter {

    /** Reallocated_Sector_Ct. */
    REALLOCATED(5, 0xFFFFL),

    /** Reported_Uncorrect. */
    REPORTED_UNCORRECTABLE(187, 0xFFFFFFFFL),

    /** Command_Timeout. */
    COMMAND_TIMEOUT(188, 0xFFFFL),

    /** Current_Pending_Sector. */
    PENDING(197, 0xFFFFFFFFL),

    /** Offline_Uncorrectable. */
    OFFLINE_UNCORRECTABLE(198, 0xFFFFFFFFL);

    private final int attribute;
    private final long largest;

    /** @param largest the largest raw value that is read as one count; past it several are packed together */
    DriveCounter(int attribute, long largest) {
        this.attribute = attribute;
        this.largest = largest;
    }

    /** @return the SMART attribute id */
    public int attribute() {
        return this.attribute;
    }

    /**
     * @param raw     the attribute's six raw bytes as one number
     * @param seagate whether Seagate made the drive
     * @return the count in them, null where this does not know how the maker packs them
     */
    public @Nullable Long countIn(long raw, boolean seagate) {
        long lowest = raw & 0xFFFFL;
        // Seagate says what the other bytes are; of another maker's 5 only the lowest count is known, so none there
        // beside something in the rest tells nothing.
        if (seagate || this == REALLOCATED && lowest > 0) {
            return lowest;
        }
        return this.isOneCount(raw) ? raw : null;
    }

    /** @return whether a value is one count, and not the packed number readings from before {@link #countIn} stored */
    boolean isOneCount(long value) {
        return value >= 0 && value <= this.largest;
    }

    /** @return what it counts, in words that start a sentence */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_counter_" + this.attribute);
    }

    /** @return the counter an attribute id is, null for one that judges nothing */
    public static @Nullable DriveCounter ofAttribute(int attribute) {
        return BlastCollection.first(values(), counter -> counter.attribute == attribute);
    }
}
