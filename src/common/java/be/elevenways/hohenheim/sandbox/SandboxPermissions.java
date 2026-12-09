package be.elevenways.hohenheim.sandbox;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.common.security.Permission;

/**
 * The permission of an app's sandbox key: making, running in and destroying its own sandboxes.
 *
 * AIDEV-NOTE: it is the whole ceiling of {@code HohenheimPrincipalKind.APPLICATION}; no account, role or grant holds
 * it, and the key an app's sandbox access owns holds nothing else, so every other route refuses that key.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class SandboxPermissions {

    public static final Permission USE = Permission.declare("hohenheim.sandboxes.use",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_sandboxes_use"), Permission.Delegation.NOT_DELEGABLE);

    private SandboxPermissions() {
    }
}
