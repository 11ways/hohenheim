package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.trap.TrapDoor;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Objects;

/**
 * THE answer to "may the SSH trap run on this server", and what it is told before each start.
 *
 * AIDEV-TODO: where the trap will stand is not decided (Jelle, 2026-12-30), so the one condition is the
 * administrator's own word ({@code hohenheim.ssh_trap.enabled}, off by default). A rule about the place (what else the
 * server may hold or reach) belongs in {@link #refusal} and nowhere else.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshTrapPlace {

    private SshTrapPlace() {
    }

    /** @return why no trap runs here, null when one may */
    public static @Nullable Microcopy refusal() {
        return HohenheimSettings.isOn(HohenheimSettings.SshTrap.ENABLED) ? null
            : HohenheimMicrocopy.VIOLATIONS.of("ssh_trap_not_here");
    }

    /**
     * @return what the trap is told: its port, and the addresses it takes no connection from, every one this
     *         installation would never ban ({@link ProtectedVisitors#ranges})
     */
    public static @NonNull TrapDoor door() {
        return new TrapDoor(Objects.requireNonNull(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.SshTrap.PORT)),
            ProtectedVisitors.ranges());
    }
}
