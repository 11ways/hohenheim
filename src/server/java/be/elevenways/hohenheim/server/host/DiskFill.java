package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.widget.common.data.UsageData;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * How full a disk is, as the attention items judge it: THE one home of the thresholds every disk warning uses.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum DiskFill implements HostAlerts.Judged {

    /** Below {@link #HIGH_FRACTION}: nothing to say. */
    ROOMY,

    /** Worth watching: backups start to fail soon. */
    HIGH,

    /** About to break rather than merely worth watching. */
    CRITICAL;

    /** From this fraction of the size in use a disk needs attention. */
    static final double HIGH_FRACTION = 0.85;

    /** From this fraction it is critical. */
    static final double CRITICAL_FRACTION = 0.95;

    /** How far under its line a fill it was judged in must fall to leave it: 80% leaves high, 90% leaves critical. */
    static final double LEAVE_MARGIN = 0.05;

    /** @return the fill of {@code usedBytes} out of {@code totalBytes}; a disk of no known size is roomy */
    public static @NonNull DiskFill of(long usedBytes, long totalBytes) {
        if (!sized(totalBytes)) {
            return ROOMY;
        }
        double fraction = (double) usedBytes / totalBytes;
        return fraction >= CRITICAL_FRACTION ? CRITICAL : fraction >= HIGH_FRACTION ? HIGH : ROOMY;
    }

    /**
     * @return {@link #of(long, long)} judged against the fill it was in: a fuller one is kept until the fill falls
     *         {@link #LEAVE_MARGIN} under that fill's line
     */
    public static @NonNull DiskFill of(long usedBytes, long totalBytes, @Nullable DiskFill was) {
        DiskFill now = of(usedBytes, totalBytes);
        if (was == null || was.ordinal() <= now.ordinal()) {
            return now;
        }
        double fraction = (double) usedBytes / totalBytes;
        for (int level = was.ordinal(); level > now.ordinal(); level--) {
            DiskFill held = values()[level];
            if (fraction >= held.fraction() - LEAVE_MARGIN) {
                return held;
            }
        }
        return now;
    }

    /** @return the fraction in use this fill starts at */
    private double fraction() {
        return switch (this) {
            case ROOMY -> 0;
            case HIGH -> HIGH_FRACTION;
            case CRITICAL -> CRITICAL_FRACTION;
        };
    }

    /** @return the whole percentage a disk's meter draws (UsageData's one share); a disk of no known size draws empty */
    public static int meterPercent(long usedBytes, long totalBytes) {
        return sized(totalBytes) ? UsageData.percentOf(usedBytes, totalBytes) : 0;
    }

    /** @return whether a size is one a fill is judged against; a stored 0 is no known size */
    private static boolean sized(long totalBytes) {
        return totalBytes > 0;
    }

    /** @return the share in use, rounded to a whole percent */
    public static @NonNull Percent percentUsed(long usedBytes, long totalBytes) {
        return Percent.of(sized(totalBytes) ? Math.round(100.0 * usedBytes / totalBytes) : 0);
    }

    /** @return the stored token */
    @Override
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** @return the member a stored token names; a token this build does not know fails closed as critical */
    public static @NonNull DiskFill ofToken(@NonNull String token) {
        DiskFill known = StoredEnum.fromStored(values(), DiskFill::token, token, "disk fill", "a server's alert");
        return known != null ? known : CRITICAL;
    }

    /** @return the severity an attention item about this disk raises, null when it raises none */
    @Override
    public @Nullable AttentionSeverity severity() {
        return switch (this) {
            case ROOMY -> null;
            case HIGH -> AttentionSeverity.WARNING;
            case CRITICAL -> AttentionSeverity.ERROR;
        };
    }

    /** @return the whole percentage in use this fill starts at, the meter's tone change: 0, 85 or 95 */
    public int fromPercent() {
        return (int) Math.round(this.fraction() * 100);
    }
}
