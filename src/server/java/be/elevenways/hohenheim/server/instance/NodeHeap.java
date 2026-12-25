package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.docker.ContainerSettings;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * How the Node.js of a runtime image is told the memory its container may use: V8's old space, where an app's objects
 * live, as {@code --max-old-space-size} in the container's {@code NODE_OPTIONS}. Declared with each built-in that runs
 * Node.js ({@link RuntimeImageSeeder.Builtin}); any other reads its container's limit itself (Java from 10 on) or runs
 * no one program.
 *
 * AIDEV-NOTE: measured 2026-12-25 with the official images on Docker with cgroup v2 (heap_size_limit of
 * v8.getHeapStatistics()): libuv reads a cgroup v2 limit from 1.45.0 on, which Node.js bundles from 20.3.0 on. The last
 * 10, 12, 16 and 18 (18.20.8 still bundles 1.44.2) size the heap by the machine: 1456, 2096, 4144 and 4144 MB in a
 * container of 256 MB on a 48 GB machine, so V8 collects late and the kernel kills the app. The last 20, 22 and 24 take
 * half their container's limit, but never less than 256 MB: 259 MB in a container of 128, 256 and 512 MB alike.
 *
 * AIDEV-NOTE: never stored, neither on an app nor on its release: a value stored there would be a changed setting of
 * every app on such an image, "Changes not live yet" on each after an update of Hohenheim, and a backup refused for it.
 * It is told where a spec is resolved (InstanceService.resolve), so a container gets it when it is made, and one made
 * before is made again at its next start, as for any changed variable (InstanceService.startsOtherwise).
 *
 * @param leastMb the heap this Node.js takes at least, however little its container may use, when it reads its
 *                container's limit itself; null when it reads none
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record NodeHeap(@Nullable Integer leastMb) {

    /** Sizes its heap by the machine: Node.js up to 20.2, on cgroup v2. */
    static final NodeHeap BY_THE_MACHINE = new NodeHeap(null);

    /** Takes half its container's limit, and never less than 256 MB: Node.js from 20.3 on. */
    static final NodeHeap BY_ITS_LIMIT = new NodeHeap(256);

    /** Where Node.js reads options of its own beside its command line, which wins over it. */
    static final String VARIABLE = "NODE_OPTIONS";

    private static final String OPTION = "--max-old-space-size";

    /** The options that size the heap, in both spellings Node.js takes: that one, its percentage, the whole heap's. */
    private static final Pattern SIZES_THE_HEAP = Pattern.compile("--max[-_](old[-_]space|heap)[-_]size");

    /** What a process holds beside its old space whatever that is: its young objects, its code and its stacks. */
    private static final int BESIDE_MB = 64;

    /**
     * What Hohenheim gives an app's Node.js when it makes the app's container, as the app is declared now.
     *
     * @param option  the option as it stands in {@code NODE_OPTIONS}
     * @param heapMb  the memory it gives the app's objects
     * @param limitMb the memory the app may use in all
     */
    public record Given(@NonNull String option, int heapMb, int limitMb) {

        /** @return the variable it is given in */
        public @NonNull String variable() {
            return VARIABLE;
        }

        /** @return what it is, when it reaches the app and what counts instead, in words */
        public @NonNull Microcopy said() {
            return HohenheimMicrocopy.INSTANCE_VARIABLE.of("variable_node_heap")
                .withArg("heap", ByteUnit.MEGABYTE.bytes(this.heapMb))
                .withArg("limit", ByteUnit.MEGABYTE.bytes(this.limitMb));
        }
    }

    /**
     * The old space of a container that may use {@code limitMb}: three quarters of it less {@link #BESIDE_MB}, and
     * never less than half (128 of 256, 320 of 512, 704 of 1024).
     *
     * AIDEV-NOTE: the rest is what the same limit holds beside it: buffers, native modules, the npm that starts the app
     * and the programs it runs (gm, cwebp). Measured 2026-12-25 on Node.js 10 to 24, a program keeping objects until V8
     * gave up: under this rule its control group peaked at 190 to 224 MB of 256, 400 to 445 of 512 and 768 to 949 of
     * 1024, so V8 always gave up first, in words; without it 16, 18 and 22 were killed by the kernel at 256.
     */
    static int mbOf(int limitMb) {
        return Math.max(1, Math.max(limitMb / 2, (int) (limitMb * 3L / 4) - BESIDE_MB));
    }

    /**
     * @param limitMb the memory a container may use, 0 for no limit
     * @return the old space to tell it, null when there is no limit or what this Node.js takes by itself is no more
     */
    @Nullable Integer mbIn(int limitMb) {
        if (limitMb <= 0) {
            return null;
        }
        int heap = mbOf(limitMb);
        return this.leastMb != null && heap >= this.leastMb ? null : heap;
    }

    /** @return the workload with its Node.js told, itself when nothing is to tell or its app says it itself */
    @NonNull InstanceSpec tell(@NonNull InstanceSpec spec) {
        StringBuilder command = new StringBuilder(trimmed(spec.env().get(IncusInstanceRuntime.START_COMMAND_VARIABLE)));
        if (spec.entrypoint() != null) {
            command.append(' ').append(String.join(" ", spec.entrypoint()));
        }
        if (spec.command() != null) {
            command.append(' ').append(String.join(" ", spec.command()));
        }
        Map<String, String> told = this.tell(spec.env(), spec.limits().maximumMemoryMb(), command.toString());
        return told == spec.env() ? spec : spec.withEnv(told);
    }

    /**
     * The environment of a command run inside a workload's container, its Node.js told as the workload's is, also in a
     * container made before that was told.
     *
     * @param own what the command is given of its own; its {@code NODE_OPTIONS} takes the workload's place
     */
    @NonNull Map<String, String> tellInside(@NonNull InstanceSpec spec, @NonNull Map<String, String> own) {
        Map<String, String> environment = new LinkedHashMap<>(own);
        String workloads = spec.env().get(VARIABLE);
        if (workloads != null) {
            environment.putIfAbsent(VARIABLE, workloads);
        }
        return this.tell(environment, spec.limits().maximumMemoryMb(), "");
    }

    /** @return the environment with the option added to what its {@code NODE_OPTIONS} holds, itself when none is due */
    private @NonNull Map<String, String> tell(@NonNull Map<String, String> environment, int limitMb,
                                              @NonNull String command) {
        String own = trimmed(environment.get(VARIABLE));
        String option = this.optionFor(own, limitMb, command);
        if (option == null) {
            return environment;
        }
        Map<String, String> told = new LinkedHashMap<>(environment);
        told.put(VARIABLE, own.isEmpty() ? option : own + " " + option);
        return told;
    }

    /** @return the option to give, null for none or when its own {@code NODE_OPTIONS} or command sizes the heap */
    private @Nullable String optionFor(@NonNull String own, int limitMb, @NonNull String command) {
        Integer heap = this.mbIn(limitMb);
        return heap == null || SIZES_THE_HEAP.matcher(own).find() || SIZES_THE_HEAP.matcher(command).find() ? null
            : OPTION + "=" + heap;
    }

    /**
     * What Hohenheim gives an app's Node.js, for whoever reads the app: told from its records alone, as its container
     * is made at its next start or deploy.
     *
     * @return null for an app on no Node.js of Hohenheim's, one that is told nothing, or one that says it itself
     */
    public static @Nullable Given givenTo(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        if (kind == null || kind.getSchema().getField(InstanceKindFields.ENVIRONMENT_VARIABLES) == null) {
            return null;
        }
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        Integer imageId = app.get(InstanceModel.RUNTIME_IMAGE_ID);
        Row image = imageId == null ? null : Models.get(RuntimeImageModel.class).findById(imageId);
        AppImageFollowers.Source source = AppImageFollowers.sourceOf(app);
        NodeHeap heap;
        if (source != null) {
            heap = source.release() == null ? null : RuntimeImages.nodeHeapUnder(source.release(), source.image());
        } else {
            boolean releases = InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND));
            if (releases && SiteSources.hasRepository(settings)) {
                // Its repository builds an image of its own; a runtime image it names gives it a command and a port.
                return null;
            }
            // An uploaded file is laid over the runtime image, whatever image the settings still name.
            String reference = releases && image != null && ArtifactDeploys.acceptedArtifact(
                app.get(InstanceModel.ID)) != null ? "" : ContainerSettings.imageReference(settings);
            heap = RuntimeImages.nodeHeapOf(reference, reference.isEmpty() ? image : null);
        }
        if (heap == null) {
            return null;
        }
        InstanceVariables variables = new InstanceVariables();
        Map<String, Object> applied = variables.applyToSettings(settings, variables.valuesFor(app), Map.of());
        String command = trimmed(applied.get("command")) + trimmed(applied.get("start_command"));
        if (command.isEmpty() && image != null) {
            command = trimmed(image.get(RuntimeImageModel.DEFAULT_COMMAND));
        }
        int limitMb = ResourceLimits.fromSettings(settings, kind.defaultFootprintMb(settings)).maximumMemoryMb();
        String option = heap.optionFor(trimmed(EnvVars.toMap(applied.get(InstanceKindFields.ENVIRONMENT_VARIABLES))
            .get(VARIABLE)), limitMb, command);
        return option == null ? null : new Given(option, mbOf(limitMb), limitMb);
    }
}
