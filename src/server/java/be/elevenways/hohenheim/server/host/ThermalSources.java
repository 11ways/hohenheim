package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.stream.Collectors;

/**
 * THE vocabulary of what a server's kernel says about heat and fans: which hwmon input is the temperature of which
 * thing a person knows (processor, mainboard, graphics card, memory), and which fan chips Hohenheim may drive.
 *
 * AIDEV-NOTE: fail closed. An input no {@link Source} claims is not shown and never counted: the nct6799 of Gobelijn
 * reports AUXTIN5, connected to nothing, at 92 degrees all day (FACTS-gobelijn-hwmon, 2026-12-16). A drive's heat is
 * not read here: it is the SMART reading's (DriveTemperature), NVMe included, so the nvme and drivetemp chips are no
 * member. The processor's limit and an amdgpu card's are taken from their sensors: amdgpu states a critical limit for
 * each of its inputs (edge, junction, memory: 110, 110 and 105 on Gobelijn's RX 6700 XT, 2026-12-17), where the card
 * slows itself down. The mainboard's and memory's chips report alarm thresholds of their own (spd5118 says 55 for DDR5
 * that runs at 44), which are no limit of the thing.
 *
 * AIDEV-NOTE: a fan chip's driver and its module are written into the privileged helper (its {@code FAN_CHIPS} line,
 * {@link #helperChips}); PrivilegedHelperDriftTest binds the two, so the helper writes no other chip's pwm. Only the
 * nct6775 family is a member: its pwm_enable says 0 full, 1 manual, 2 and above one of the chip's own automatic modes
 * (Linux's nct6775 documentation), read on Gobelijn's nct6799 on 2026-12-16.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ThermalSources {

    /**
     * A thing that has a temperature, in a person's words.
     *
     * @param token  its stored token
     * @param order  where it stands in a list of temperatures
     * @param device whether it is a device a machine may have several of: one row each, by the device its sensors
     *               belong to, judged by the heat warning drives are (UsageTrouble.Rule#DRIVE_HEAT) and followed by
     *               every fan Hohenheim drives
     */
    public record Thing(@NonNull String token, int order, boolean device) {

        /** @return its name as a person says it */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_thing_" + this.token);
        }
    }

    /** The processor: the server's one temperature in lists and on its overview. */
    public static final Thing PROCESSOR = new Thing("processor", 1, false);

    /** The mainboard. */
    public static final Thing MAINBOARD = new Thing("mainboard", 2, false);

    /** A graphics card, the processor's own graphics included. */
    public static final Thing GRAPHICS = new Thing("graphics", 3, true);

    /** The memory. */
    public static final Thing MEMORY = new Thing("memory", 4, false);

    /** Every thing, in the order a list of temperatures shows them. */
    public static final List<Thing> THINGS = List.of(PROCESSOR, MAINBOARD, GRAPHICS, MEMORY);

    /**
     * One input that is the temperature of a thing.
     *
     * @param driver       the hwmon chip's name
     * @param label        its {@code temp*_label}, null for any input of the chip
     * @param thing        what it is the temperature of
     * @param limitRead    whether the sensor's own critical limit (else its highest) is the thing's limit
     * @param assumedLimit the limit of a thing whose sensor states none, null for none
     */
    public record Source(@NonNull String driver, @Nullable String label, @NonNull Thing thing, boolean limitRead,
                         @Nullable Integer assumedLimit) {

        boolean claims(HostReadings.@NonNull Sensor sensor) {
            return this.driver.equals(sensor.chip()) && (this.label == null || this.label.equals(sensor.label()));
        }
    }

    /**
     * The limit of an AMD processor whose k10temp or zenpower states none, in degrees Celsius: the Tjmax of Ryzen 3000
     * to 9000 desktop processors (AMD's specifications); a mobile one throttles at the same.
     */
    public static final int AMD_PROCESSOR_LIMIT = 95;

    /** Every source: an input none of them claims is not a temperature of anything. */
    public static final List<Source> SOURCES = List.of(
        new Source("k10temp", null, PROCESSOR, false, AMD_PROCESSOR_LIMIT),
        new Source("zenpower", null, PROCESSOR, false, AMD_PROCESSOR_LIMIT),
        new Source("coretemp", null, PROCESSOR, true, null),
        new Source("cpu_thermal", null, PROCESSOR, true, null),
        new Source("soc_thermal", null, PROCESSOR, true, null),
        new Source("nct6106", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6116", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6775", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6776", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6779", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6791", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6792", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6793", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6795", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6796", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6797", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6798", "SYSTIN", MAINBOARD, false, null),
        new Source("nct6799", "SYSTIN", MAINBOARD, false, null),
        new Source("amdgpu", null, GRAPHICS, true, null),
        new Source("radeon", null, GRAPHICS, false, null),
        new Source("nouveau", null, GRAPHICS, false, null),
        new Source("spd5118", null, MEMORY, false, null),
        new Source("jc42", null, MEMORY, false, null));

    /**
     * A fan chip Hohenheim may drive.
     *
     * @param driver the hwmon chip's name
     * @param module the kernel module that drives it, loaded at every start once a fan of it is driven
     */
    public record FanChip(@NonNull String driver, @NonNull String module) {
    }

    /** Every fan chip Hohenheim may drive; a server with none of them runs its fans itself. */
    public static final List<FanChip> FAN_CHIPS = List.of(
        new FanChip("nct6106", "nct6775"), new FanChip("nct6116", "nct6775"), new FanChip("nct6775", "nct6775"),
        new FanChip("nct6776", "nct6775"), new FanChip("nct6779", "nct6775"), new FanChip("nct6791", "nct6775"),
        new FanChip("nct6792", "nct6775"), new FanChip("nct6793", "nct6775"), new FanChip("nct6795", "nct6775"),
        new FanChip("nct6796", "nct6775"), new FanChip("nct6797", "nct6775"), new FanChip("nct6798", "nct6775"),
        new FanChip("nct6799", "nct6775"));

    /** The lowest pwm_enable of a fan chip that is one of its own automatic modes: 0 is full, 1 manual. */
    public static final int CHIP_MODES_FROM = 2;

    private ThermalSources() {
    }

    /** @return the source that claims a sensor, null for an input that is the temperature of nothing */
    public static @Nullable Source sourceOf(HostReadings.@NonNull Sensor sensor) {
        for (Source source : SOURCES) {
            if (source.claims(sensor)) {
                return source;
            }
        }
        return null;
    }

    /** @return the device a hwmon chip is a sensor of, by its name alone: one that sleeps says no more; or null */
    static @Nullable Thing deviceOf(@NonNull String chip) {
        for (Source source : SOURCES) {
            if (source.driver().equals(chip) && source.thing().device()) {
                return source.thing();
            }
        }
        return null;
    }

    /** @return the fan chip of that driver, null for one Hohenheim does not drive */
    public static @Nullable FanChip fanChip(@Nullable String driver) {
        for (FanChip chip : FAN_CHIPS) {
            if (chip.driver().equals(driver)) {
                return chip;
            }
        }
        return null;
    }

    /** @return the thing a stored token names, null for one this build does not know */
    public static @Nullable Thing thing(@Nullable Object token) {
        for (Thing thing : THINGS) {
            if (thing.token().equals(token)) {
                return thing;
            }
        }
        return null;
    }

    /** @return the limit a sensor gives its thing: its critical, else its highest, else the source's assumed one */
    public static @Nullable Integer limitOf(@NonNull Source source, HostReadings.@NonNull Sensor sensor) {
        // A card states no limit at all (Raphael's edge): neither its critical nor its highest.
        Double stated = !source.limitRead() ? null : sensor.critical() != null ? sensor.critical() : sensor.highest();
        return stated != null && stated > 0 ? (Integer) (int) Math.round(stated) : source.assumedLimit();
    }

    /** @return the helper's {@code FAN_CHIPS} words, {@code <driver>:<module>} each, in this list's order */
    public static @NonNull String helperChips() {
        return FAN_CHIPS.stream().map(chip -> chip.driver() + ":" + chip.module()).collect(Collectors.joining(" "));
    }
}
