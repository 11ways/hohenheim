package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The roles of the node a test runs as. The snapshot is the whole process's: a test that declares others puts back what
 * stood.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NodeRoles {

    private NodeRoles() {
    }

    /** Declares the node's role set and snapshots it, the way a boot's settings load does. */
    public static void declare(@NonNull Set<Role> enabled) {
        for (Role role : Role.values()) {
            Zenit.SETTINGS_VALUES.setValue(role.setting(), enabled.contains(role));
        }
        HohenheimRoles.capture();
    }

    /** @return the role set the node runs with now */
    public static @NonNull Set<Role> declared() {
        return Arrays.stream(Role.values()).filter(HohenheimRoles::enabled).collect(Collectors.toSet());
    }
}
