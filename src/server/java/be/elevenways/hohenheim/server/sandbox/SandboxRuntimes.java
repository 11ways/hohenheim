package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.KeyedRegistry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE registry of the ways a task sandbox is confined, by token; a token it does not hold is no runtime, so a sandbox
 * of a runtime this build does not know is never run (it fails closed: the sweep destroys it).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxRuntimes {

    private static final KeyedRegistry<String, SandboxRuntime> RUNTIMES =
        KeyedRegistry.create(HohenheimIds.id("sandbox_runtime"));

    /** A plain container under the confined hardening profile: what every sandbox is made as today. */
    public static final SandboxRuntime CONTAINER = register(new SandboxRuntime() {

        @Override
        public @NonNull String token() {
            return "container";
        }

        @Override
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.HOHENHEIM.of("sandbox_runtime_container");
        }

        @Override
        public ContainerHardening.@NonNull Profile profile(ContainerHardening.@NonNull Confinement confinement) {
            return ContainerHardening.confined(confinement);
        }
    });

    private SandboxRuntimes() {
    }

    private static @NonNull SandboxRuntime register(@NonNull SandboxRuntime runtime) {
        RUNTIMES.add(runtime.token(), runtime);
        return runtime;
    }

    /** @return the runtime of a token, null for none */
    public static @Nullable SandboxRuntime get(@Nullable String token) {
        return token == null ? null : RUNTIMES.get(token);
    }
}
