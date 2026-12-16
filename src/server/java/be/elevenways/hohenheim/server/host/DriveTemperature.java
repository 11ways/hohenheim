package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A drive's temperature as its SMART read said it, and the limit it is judged against.
 *
 * AIDEV-NOTE: the fields are smartmontools' own, the same for ATA and NVMe (ataprint.cpp and nvmeprint.cpp, read at
 * RELEASE_7_3, RELEASE_7_4 and master on 2026-12-16): {@code temperature.current} from attribute 194/190, SCT status
 * or device statistics, and {@code op_limit_max}, the drive's own highest operating temperature, from SCT status
 * (ACS-4), the SCT temperature history ("recommended"), device statistics page 5 ("Specified Maximum Operating
 * Temperature") or, from smartctl 7.5, an NVMe drive's warning composite threshold. Each writes the global object
 * over the last, and a history may say 0 after a status said 60, so the lowest stated limit above zero is the
 * drive's. Attribute 190/194 thresholds are not read: their normalized scale is the vendor's (Seagate's 190 counts
 * 100 minus the temperature), so a limit read from them would be a guess. An ATA drive stating none is judged
 * against {@link #ASSUMED_LIMIT}, said as assumed; an NVMe drive stating none by its own Critical Warning bit 1
 * (temperature past its threshold), which smartctl 7.4 reports without the threshold's number.
 *
 * @param celsius the temperature now, in degrees Celsius
 * @param limit   the limit it is judged against, null for an NVMe drive judged by its warning bit alone
 * @param stated  whether the drive stated {@code limit} itself, rather than it being {@link #ASSUMED_LIMIT}
 * @param warned  whether an NVMe drive raised its temperature warning (Critical Warning bit 1)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record DriveTemperature(int celsius, @Nullable Integer limit, boolean stated, boolean warned) {

    /**
     * The limit of an ATA drive that states none, in degrees Celsius: the highest operating temperature most hard
     * drives are specified for (WD Red Plus 65, Seagate Exos and Toshiba N300 60 to 65), the lower end taken.
     */
    public static final int ASSUMED_LIMIT = 60;

    /**
     * @param document smartctl's JSON answer for one drive
     * @param log      the health log an NVMe drive was judged by, which carries its own warning; null for an ATA drive
     * @return the drive's temperature and limit, null when it reports no temperature
     */
    public static @Nullable DriveTemperature read(@NonNull Map<?, ?> document, StorageDevice.@Nullable HealthLog log) {
        if (!(document.get("temperature") instanceof Map<?, ?> temperature)
                || !(temperature.get("current") instanceof Number current)) {
            return null;
        }
        Integer limit = null;
        for (Object holder : Arrays.asList(temperature, objectAt(document, "ata_sct_status", "temperature"),
                objectAt(document, "ata_sct_temperature_history", "temperature"))) {
            if (holder instanceof Map<?, ?> stated && stated.get("op_limit_max") instanceof Number max
                    && max.intValue() > 0 && (limit == null || max.intValue() < limit)) {
                limit = max.intValue();
            }
        }
        boolean warned = log != null && log.hot();
        if (limit != null) {
            return new DriveTemperature(current.intValue(), limit, true, warned);
        }
        return log != null ? new DriveTemperature(current.intValue(), null, false, warned)
            : new DriveTemperature(current.intValue(), ASSUMED_LIMIT, false, false);
    }

    /** @return whether it is at or over its limit, or warned of its heat itself */
    public boolean atLimit() {
        return this.warned || this.limit != null && this.celsius >= this.limit;
    }

    /**
     * @param margin the degrees under its limit it must fall to
     * @return whether it cooled down from its limit: its warning gone and, where it has a limit, more than
     *         {@code margin} degrees under it
     */
    public boolean cooled(double margin) {
        return !this.warned && (this.limit == null || this.celsius < this.limit - margin);
    }

    /** @return {@code words} followed by the temperature and the limit it is judged against */
    public @NonNull Microcopy said(@NonNull Microcopy words) {
        String key = this.limit == null ? "drive_temperature_alone"
            : this.stated ? "drive_temperature" : "drive_temperature_assumed";
        Microcopy said = HohenheimMicrocopy.STORAGE_HEALTH.of(key).withArg("words", words)
            .withArg("celsius", this.celsius);
        return this.limit == null ? said : said.withArg("limit", this.limit);
    }

    /** @return the drive named {@code drive} at its temperature, measured against the limit that made it too hot */
    public @NonNull Microcopy hotWords(@NonNull Microcopy drive) {
        String key = this.limit == null || this.warned && this.celsius < this.limit ? "drive_heat_warned"
            : this.stated ? "drive_heat_limit" : "drive_heat_assumed";
        Microcopy said = HohenheimMicrocopy.STORAGE_HEALTH.of(key).withArg("drive", drive)
            .withArg("celsius", this.celsius);
        return this.limit == null ? said : said.withArg("limit", this.limit);
    }

    /** @return the temperature as the host record stores it */
    public @NonNull Map<String, Object> toMap() {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("celsius", this.celsius);
        stored.put("limit", this.limit);
        stored.put("stated", this.stated);
        stored.put("warned", this.warned);
        return stored;
    }

    /** @return the temperature a stored value holds, null for none or one without its degrees */
    public static @Nullable DriveTemperature fromStored(@Nullable Object raw) {
        if (!(raw instanceof Map<?, ?> stored) || !(stored.get("celsius") instanceof Number celsius)) {
            return null;
        }
        return new DriveTemperature(celsius.intValue(),
            stored.get("limit") instanceof Number limit ? limit.intValue() : null,
            Boolean.TRUE.equals(stored.get("stated")), Boolean.TRUE.equals(stored.get("warned")));
    }

    private static @Nullable Object objectAt(@NonNull Map<?, ?> document, @NonNull String outer,
                                             @NonNull String inner) {
        return document.get(outer) instanceof Map<?, ?> holder ? holder.get(inner) : null;
    }
}
