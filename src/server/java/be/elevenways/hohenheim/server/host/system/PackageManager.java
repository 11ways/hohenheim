package be.elevenways.hohenheim.server.host.system;

import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Map;

/**
 * What a server's packages are kept by: how the words its privileged helper prints of them are read.
 *
 * AIDEV-NOTE: the helper runs the package manager (its updates-* arms), so a new one is a member here and its own part
 * of those arms. A server none of them speaks for says which system it runs and claims nothing of updates.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface PackageManager {

    /** @return its key in {@link PackageManagers#REGISTRY} */
    @NonNull Identifier id();

    /** @return whether these sections of updates-read are of a machine it keeps the packages of */
    boolean speaksFor(@NonNull Map<String, List<String>> sections);

    /** @return the machine's state, from the sections of updates-read */
    @NonNull SystemState read(@NonNull Map<String, List<String>> sections);

    /** @return every installed package, from what updates-read packages printed */
    @NonNull List<SystemState.Installed> installed(@NonNull String said);

    /** @return what an install would do, from what updates-rehearse printed */
    @NonNull SystemRehearsal rehearsal(@NonNull String said);
}
