package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * The installation's limits of one task sandbox, read once per call, each held to a floor a setting cannot go below.
 *
 * @param memoryMb       a sandbox's memory, and the most one may ask
 * @param cpuPercent     its CPU share in percent of one core
 * @param pids           the most processes it may have at once
 * @param workMb         the size of its working folder
 * @param tmpMb          the size of its /tmp
 * @param outputBytes    the most output of one command an app is given
 * @param fileBytes      the largest file in or out
 * @param idle           how long unused before it is destroyed
 * @param longestCommand the longest one command may run
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SandboxLimits(int memoryMb, int cpuPercent, int pids, int workMb, int tmpMb, long outputBytes,
                            long fileBytes, @NonNull Duration idle, @NonNull Duration longestCommand) {

    /** The least memory a sandbox is made with or may ask: below it no shell starts. */
    public static final int MIN_MEMORY_MB = 16;

    /** @return the limits the settings say, each at least its floor */
    public static @NonNull SandboxLimits fromSettings() {
        return new SandboxLimits(
            Math.max(MIN_MEMORY_MB, read(HohenheimSettings.Sandboxes.MEMORY_MB, 256)),
            Math.max(5, read(HohenheimSettings.Sandboxes.CPU_PERCENT, 100)),
            Math.max(8, read(HohenheimSettings.Sandboxes.PIDS, 64)),
            Math.max(1, read(HohenheimSettings.Sandboxes.WORK_MB, 64)),
            Math.max(1, read(HohenheimSettings.Sandboxes.TMP_MB, 16)),
            ByteUnit.KILOBYTE.bytes(Math.max(1, read(HohenheimSettings.Sandboxes.OUTPUT_KB, 1024))),
            ByteUnit.KILOBYTE.bytes(Math.max(1, read(HohenheimSettings.Sandboxes.FILE_KB, 8192))),
            Duration.ofMinutes(Math.max(1, read(HohenheimSettings.Sandboxes.IDLE_MINUTES, 15))),
            Duration.ofSeconds(Math.max(1, read(HohenheimSettings.Sandboxes.TIMEOUT_SECONDS, 300))));
    }

    private static int read(@NonNull SettingDefinition<Integer> setting, int fallback) {
        Integer value = Zenit.SETTINGS_VALUES.getValue(setting);
        return value != null ? value : fallback;
    }
}
