package be.elevenways.hohenheim.server;

import be.elevenways.protoblast.common.Blast;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * One named step of Hohenheim's own runtime, on a role or always.
 *
 * @param roles   the roles any one of which the step needs, none for every node
 * @param skipped what a node without the roles says did not start, null when it says nothing
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
record HostStep(@NonNull String name, @NonNull List<HohenheimRoles.Role> roles, @Nullable String skipped,
                @NonNull Runnable work) {

    HostStep {
        roles = List.copyOf(roles);
    }

    static @NonNull HostStep always(@NonNull String name, @NonNull Runnable work) {
        return new HostStep(name, List.of(), null, work);
    }

    static @NonNull HostStep on(HohenheimRoles.@NonNull Role role, @NonNull String name, @NonNull Runnable work) {
        return new HostStep(name, List.of(role), null, work);
    }

    /** @param skipped what a node without the role logs: a skipped role must never be silent */
    static @NonNull HostStep on(HohenheimRoles.@NonNull Role role, @NonNull String name, @NonNull String skipped,
                                @NonNull Runnable work) {
        return new HostStep(name, List.of(role), skipped, work);
    }

    /** A step any one of {@code roles} runs; {@code skipped} is what a node with none of them logs. */
    static @NonNull HostStep onAny(@NonNull List<HohenheimRoles.Role> roles, @NonNull String name,
                                   @NonNull String skipped, @NonNull Runnable work) {
        return new HostStep(name, roles, skipped, work);
    }

    /**
     * Runs the step of a boot, logging instead of propagating whatever it throws, as {@link #stop} does: the boot
     * thread goes on to the next step, never out of the boot with an uncaught throw (S2).
     */
    void start() {
        if (!this.enabled()) {
            if (this.skipped != null) {
                Blast.slog("hohenheim.role_disabled", Map.of(
                    "role", this.roles.stream().map(HohenheimRoles.Role::token).collect(Collectors.joining(",")),
                    "skipped", this.skipped));
            }
            return;
        }
        try {
            this.work.run();
        } catch (RuntimeException | Error failed) {
            Blast.slog("hohenheim.boot_step_failed", Map.of(
                "step", this.name,
                "error", String.valueOf(failed)));
        }
    }

    /** Runs the step of a stop, logging instead of propagating whatever it throws: the next step still runs. */
    void stop() {
        if (!this.enabled()) {
            return;
        }
        try {
            this.work.run();
        } catch (RuntimeException | Error failed) {
            Blast.slog("hohenheim.shutdown_step_failed", Map.of(
                "step", this.name,
                "error", String.valueOf(failed)));
        }
    }

    private boolean enabled() {
        return this.roles.isEmpty() || this.roles.stream().anyMatch(HohenheimRoles::enabled);
    }
}
