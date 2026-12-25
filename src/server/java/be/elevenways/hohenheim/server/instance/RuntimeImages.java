package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.SourceMarks;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.cms.HohenheimSettingsSections;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerReclaim;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE runtime image ("yolk") lane: resolve the row a record runs from, and make that image
 * actually present on the host that has to start it.
 *
 * AIDEV-NOTE: there is no registry (by design), so
 * "present" means BUILT HERE. The Docker variant is built through the same sandboxed build
 * lane a tenant Dockerfile rides ({@code SandboxedBuilds}) rather than through the daemon's
 * {@code /build} endpoint -- {@code DockerClient}'s docblock forbids reintroducing that
 * endpoint because it has no sandbox to add, and a repository-owned Dockerfile is not a
 * reason to open a door that stays open for everyone.
 *
 * AIDEV-NOTE: the Incus variant is the SAME image, converted. {@code docker export} of a
 * container created from the built image is a rootfs tarball, and that plus a two-line
 * metadata tarball is exactly what {@code incus image import} takes. The alternatives were
 * measured against this: an {@code oci:} remote needs a registry we deliberately do not
 * have, and distrobuilder would mean a SECOND package list to keep in step with the
 * Dockerfile -- the vocabulary duplication the yolk/egg split exists to avoid. Both live
 * hosts run Docker and Incus side by side, which is what makes the conversion local.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class RuntimeImages {

    /** Where {@code processServerResources} packs the in-repo {@code images/} tree. */
    public static final String RESOURCE_ROOT = "hohenheim-images/";

    /** Long enough for an image build plus an export on a small host. */
    private static final long HOST_TIMEOUT_SECONDS = 15 * 60;

    /** Stable archive metadata: staging time is not build input. */
    private static final FileTime STAGED_TIME = FileTime.fromMillis(0);
    private static final ConcurrentHashMap<String, String> CONTEXT_IDENTITIES = new ConcurrentHashMap<>();

    private RuntimeImages() {
    }

    /**
     * The runtime image a record declares.
     *
     * @throws Violations {@code runtime_image_required} when the record names none,
     *         {@code runtime_image_unknown} when it names one that is gone or disabled
     */
    public static @NonNull Row requireFor(@NonNull Row instance) {

        Integer imageId = instance.get(InstanceModel.RUNTIME_IMAGE_ID);

        if (imageId == null) {
            throw Violations.ofField(InstanceModel.RUNTIME_IMAGE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("runtime_image_required"));
        }

        Row image = Models.get(RuntimeImageModel.class).findById(imageId);

        if (image == null || !Boolean.TRUE.equals(image.get(RuntimeImageModel.ENABLED))) {
            throw Violations.ofField(InstanceModel.RUNTIME_IMAGE_ID.getName(), imageId,
                HohenheimMicrocopy.VIOLATIONS.of("runtime_image_unknown")
                    .withArg("id", String.valueOf(imageId)));
        }

        return image;
    }

    /**
     * The image reference for one host runtime.
     *
     * @throws Violations when the image declares no variant for that runtime -- a null
     *         {@code incus_image} is the picker's "cannot run on an Incus host", and this
     *         is the same refusal arriving at deploy time for a record that got past it
     */
    public static @NonNull String referenceFor(@NonNull Row image, @NonNull String runtime) {

        String reference = HostModel.RUNTIME_INCUS.equals(runtime)
            ? image.get(RuntimeImageModel.INCUS_IMAGE)
            : image.get(RuntimeImageModel.DOCKER_IMAGE);

        if (reference == null || reference.isBlank()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("runtime_image_no_variant")
                .withArg("name", String.valueOf((Object) image.get(RuntimeImageModel.NAME)))
                .withArg("runtime", HostModel.runtimeLabel(runtime)));
        }

        return reference.trim();
    }

    /**
     * Whether a stored reference names this runtime image's Docker variant.
     *
     * AIDEV-NOTE: a built-in's tag counts the versions of its recipe (RuntimeImageSeeder) and moves with Hohenheim, so
     * a backup or a template written before an update names the same image under an older one. Another tag of an image of
     * the server's own is another image: its operator chose it.
     *
     * @return true for its own reference, and for any other tag of a built-in's
     */
    public static boolean isNamedBy(@NonNull Row image, @Nullable Object reference) {

        String named = trimmed(reference);
        String own = trimmed(image.get(RuntimeImageModel.DOCKER_IMAGE));

        return named.equals(own) || Boolean.TRUE.equals(image.get(RuntimeImageModel.BUILTIN))
            && !named.isEmpty() && DockerReclaim.repositoryOf(named).equals(DockerReclaim.repositoryOf(own));
    }

    /**
     * The enabled built-in runtime image whose Docker variant {@code reference} names, which this Hohenheim builds on a
     * server from its packaged context; null for any other reference, an image a registry serves.
     */
    public static @Nullable Row builtinFor(@NonNull String reference) {

        return Models.get(RuntimeImageModel.class).find()
            .where(RuntimeImageModel.DOCKER_IMAGE.eq(reference.trim()))
            .where(RuntimeImageModel.BUILTIN.eq(true))
            .where(RuntimeImageModel.ENABLED.eq(true))
            .first();
    }

    /**
     * How the Node.js of a container made on one of Hohenheim's own runtime images is told its memory.
     *
     * @param reference the image the container is made from, as it is named; one naming a built-in decides
     * @param image     the runtime image its record names, null for none: an image of the server's own runs the Node.js
     *                  of the recipe it is built from
     * @return null for a container on none of them, or on one whose programs are told nothing
     */
    static @Nullable NodeHeap nodeHeapOf(@NonNull String reference, @Nullable Row image) {
        RuntimeImageSeeder.Builtin named = RuntimeImageSeeder.named(reference);
        return named != null ? named.nodeHeap() : image == null ? null : RuntimeImageSeeder.nodeHeapOf(image);
    }

    /**
     * {@link #nodeHeapOf} of the image under a workload's container.
     *
     * AIDEV-NOTE: a release names no runtime image of its own: the image it was made on is what it recorded, else what
     * the build of the image it stands on says, and its application's only when neither tells. A roll back so keeps the
     * figure of the Node.js it runs, whatever image its application names since. A built-in named by its reference costs
     * no read of the database.
     *
     * @param workload  the record whose container it is; for one that takes its image from an app, that app's release
     * @param reference the image it runs
     */
    static @Nullable NodeHeap nodeHeapUnder(@NonNull Row workload, @NonNull String reference) {
        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        if (!ReleaseKind.ID.toString().equals(workload.get(InstanceModel.KIND))) {
            Integer imageId = workload.get(InstanceModel.RUNTIME_IMAGE_ID);
            return nodeHeapOf(reference, imageId == null || RuntimeImageSeeder.named(reference) != null ? null
                : images.findById(imageId));
        }
        String made = SourceMarks.runtimeReferenceOf(workload);
        if (made == null || RuntimeImageSeeder.named(made) != null) {
            return made == null ? null : nodeHeapOf(made, null);
        }
        Integer imageId = SourceMarks.runtimeImageIdUnder(workload);
        if (imageId == null) {
            Row application = Models.get(InstanceModel.class).findById(workload.get(InstanceModel.GENERATED_FOR_ID));
            imageId = application == null ? null : application.get(InstanceModel.RUNTIME_IMAGE_ID);
        }
        Row image = imageId == null ? null : images.findById(imageId);
        return image == null || !made.isEmpty() && !isNamedBy(image, made) ? null : nodeHeapOf(made, image);
    }

    /**
     * Make this runtime image present on a host, building it there if it is not.
     *
     * Idempotent and cheap on the common path: an image the host already has costs one
     * inspect (Docker) or one {@code incus image info} (Incus).
     *
     * @throws Violations naming the failure; a workspace must never start from an image
     *         nobody built
     */
    public static void ensurePresent(@NonNull Row image, @NonNull String serverName,
                                     @NonNull String runtime) {

        HostPreparation missing = missingOn(image, serverName, runtime);

        if (missing != null) {
            missing.make();
        }
    }

    /**
     * This runtime image's build on a host that does not hold it yet: the check {@link #ensurePresent} makes (one
     * inspect on Docker, one {@code incus image info} on Incus) and the build it runs.
     *
     * @return the build, null when the host holds the image
     * @throws Violations {@code runtime_image_no_variant} when the image has no variant for the host's runtime
     */
    public static @Nullable HostPreparation missingOn(@NonNull Row image, @NonNull String serverName,
                                                      @NonNull String runtime) {

        return HostModel.RUNTIME_INCUS.equals(runtime)
            ? missingIncusImage(image, serverName)
            : missingDockerImage(image, serverName);
    }

    /** @return the build of this runtime image on the host {@code serverName} through {@code build}, with its words */
    public static @NonNull HostPreparation building(@NonNull Row image, @NonNull String serverName,
                                                    @NonNull Runnable build) {

        String name = String.valueOf((Object) image.get(RuntimeImageModel.NAME));

        return new HostPreparation(
            HohenheimMicrocopy.INSTANCE.of("host_prepare_building_runtime_image").withArg("image", name)
                .withArg("host", serverName),
            HohenheimMicrocopy.INSTANCE.of("host_prepare_built_runtime_image").withArg("image", name)
                .withArg("host", serverName),
            build);
    }

    /**
     * The quota this runtime image builds under on a host: the build settings', with at least the memory and wall
     * clock a built-in declares its build needs ({@link RuntimeImageSeeder#buildMemoryMbOf},
     * {@link RuntimeImageSeeder#buildTimeoutSecondsOf}), judged by the host's memory capacity check before anything
     * starts.
     *
     * AIDEV-NOTE: a build given less than it needs is killed for memory minutes in (node-24-chrome under the default
     * 2048 MiB, live 2026-12-04); a host that cannot give the figure refuses it here, in words naming the figure and
     * what the host can give. The build memory setting with the tool that sets it is named as the way out only when
     * lowering it can make the build fit: the image's declared need is the floor no setting goes under.
     *
     * @throws Violations {@code runtime_image_build_failed} with the memory the build needs as its reason
     */
    public static @NonNull BuildQuota buildQuota(@NonNull Row image, @NonNull String serverName) {

        BuildQuota quota = BuildQuota.fromSettings();
        Integer declared = RuntimeImageSeeder.buildMemoryMbOf(image);
        Integer seconds = RuntimeImageSeeder.buildTimeoutSecondsOf(image);

        if (declared != null) {
            quota = quota.withMemoryAtLeast(declared);
        }
        if (seconds != null) {
            quota = quota.withTimeoutAtLeast(seconds);
        }
        Row server = Models.get(HostModel.class).findByName(serverName);
        Long free = server == null ? null : InstanceCapacity.freeMbShortOf(server.get(HostModel.ID), quota.memoryMb());

        if (free != null) {
            // Lowering the setting never takes the figure under the declared need: name it only where that fits.
            boolean settingHelps = declared == null || declared <= free;
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("runtime_image_build_failed")
                .withArg("name", String.valueOf((Object) image.get(RuntimeImageModel.NAME)))
                .withArg("reason", HohenheimMicrocopy.VIOLATIONS.of(settingHelps
                        ? "runtime_image_build_memory_setting" : "runtime_image_build_memory_declared")
                    .withArg("needed", ByteUnit.MEGABYTE.bytes(quota.memoryMb()))
                    .withArg("declared", ByteUnit.MEGABYTE.bytes(declared == null ? 0 : declared))
                    .withArg("server", HostModel.labelOf(server))
                    .withArg("free", ByteUnit.MEGABYTE.bytes(free))
                    .withArg("tool", HohenheimSettingsSections.offering(HohenheimSettings.Builds.GROUP).writeTool())
                    .withArg("argument", HohenheimSettings.Builds.MEMORY_LIMIT_MB.getInputName())));
        }

        return quota;
    }

    // -- docker ----------------------------------------------------------------

    /** @return the build of the Docker variant on the host when its daemon does not have it yet, null when it does */
    private static @Nullable HostPreparation missingDockerImage(@NonNull Row image, @NonNull String serverName) {

        String reference = referenceFor(image, HostModel.RUNTIME_DOCKER);
        DockerClient docker = new HostService().clientFor(serverName);

        try {
            docker.inspectImage(reference);
            return null;
        } catch (IOException absent) {
            return building(image, serverName, () -> buildDockerImage(image, serverName, reference, docker));
        }
    }

    /**
     * Build the Docker variant on the host from its packaged context, tagged {@code reference}.
     *
     * @return the finished build: its record and the image it loaded
     * @throws Violations {@code runtime_image_build_failed} naming why it did not build
     */
    static SandboxedBuilds.@NonNull Result buildDockerImage(@NonNull Row image, @NonNull String serverName,
                                                            @NonNull String reference, @NonNull DockerClient docker) {

        Blast.log("RUNTIME IMAGE:", reference, "is not on", serverName,
            "- building it from its packaged context");

        BuildQuota quota = buildQuota(image, serverName);
        Path context = materializeContext(image);

        try {
            SandboxedBuilds.Result result = new SandboxedBuilds(docker, serverName)
                .run(new BuildRequest(RuntimeImageModel.MODEL_ID, idOf(image),
                    BuildOperationModel.KIND_DOCKERFILE, context, null, reference,
                    Map.of(), contextFingerprint(image), null, quota));

            if (!result.succeeded() || result.imageId() == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("runtime_image_build_failed")
                    .withArg("name", String.valueOf((Object) image.get(RuntimeImageModel.NAME)))
                    .withArg("reason", String.valueOf(result.failureReason())));
            }
            return result;
        } finally {
            deleteTree(context);
        }
    }

    // -- incus -----------------------------------------------------------------

    /**
     * @return the import of this runtime image into the host's Incus image store when that store does not hold it
     *         yet, null when it does
     */
    private static @Nullable HostPreparation missingIncusImage(@NonNull Row image, @NonNull String serverName) {

        String alias = referenceFor(image, HostModel.RUNTIME_INCUS);
        Row server = Models.get(HostModel.class).findByName(serverName);

        if (server == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_host_unknown")
                .withArg("name", serverName));
        }

        HostShell shell = HostShell.forHost(server);

        HostShell.Result present = shell.run(ServerPrograms.INCUS.command() + " image info " + HostShell.quote(alias)
            + " >/dev/null 2>&1");

        if (present.ok()) {
            return null;
        }

        return building(image, serverName, () -> importIncusImage(image, serverName, alias, shell));
    }

    /**
     * Import this runtime image into the host's Incus image store, building its rootfs on
     * that same host.
     *
     * AIDEV-NOTE: entirely over {@link HostShell}, and NOT through {@code SandboxedBuilds}
     * like the Docker lane. A host that declares the incus runtime addresses no Docker
     * daemon at all ({@code HostService.transportFor} refuses by name, deliberately, so
     * a "docker" call for an Incus host cannot land on the controller's own daemon), so
     * there is no client to hand a build to. The context is shipped to the host and built
     * with its own docker CLI instead.
     *
     * AIDEV-NOTE: that makes Docker a REQUIREMENT on an Incus host that carries workspaces,
     * and this refuses by name when it is missing rather than failing inside the import.
     * The alternative was a distrobuilder definition per image -- a SECOND package list
     * beside the Dockerfile, which is exactly the vocabulary duplication the yolk/egg split
     * exists to remove. Both live twins run Docker and Incus side by side.
     */
    private static void importIncusImage(@NonNull Row image, @NonNull String serverName,
                                         @NonNull String alias, @NonNull HostShell shell) {

        Blast.log("RUNTIME IMAGE:", alias, "is not in the Incus store on", serverName,
            "- converting it there");

        if (ServerPrograms.missing(shell, ServerPrograms.DOCKER)) {
            throw Violations.ofForm(ServerPrograms.missingWords(ServerPrograms.DOCKER,
                ServerPrograms.nameOf(serverName),
                HohenheimMicrocopy.HOST_PROGRAM.of("so_runtime_image")
                    .withArg("name", String.valueOf((Object) image.get(RuntimeImageModel.NAME)))));
        }

        String dockerReference = referenceFor(image, HostModel.RUNTIME_DOCKER);
        String description = String.valueOf((Object) image.get(RuntimeImageModel.NAME));
        Path context = materializeContext(image);

        try {
            // One snippet, one failure mode: `set -e` makes any step's failure the script's
            // exit code, and the temp directory is removed on every path.
            String script = "set -e\n"
                + "tmp=$(mktemp -d)\n"
                + "trap 'rm -rf \"$tmp\"' EXIT\n"
                + "mkdir -p \"$tmp/ctx\"\n"
                + shipContext(context)
                + ServerPrograms.DOCKER.command() + " build -q -t " + HostShell.quote(dockerReference)
                + " \"$tmp/ctx\"\n"
                + "cid=$(" + ServerPrograms.DOCKER.command() + " create " + HostShell.quote(dockerReference)
                + " /bin/true)\n"
                + ServerPrograms.DOCKER.command() + " export \"$cid\" | gzip > \"$tmp/rootfs.tar.gz\"\n"
                + ServerPrograms.DOCKER.command() + " rm \"$cid\" >/dev/null\n"
                + "printf 'architecture: %s\\ncreation_date: %s\\nproperties:\\n"
                + "  description: %s\\n  os: hohenheim\\n  release: runtime\\n' "
                + "\"$(uname -m)\" \"$(date +%s)\" " + HostShell.quote(description)
                + " > \"$tmp/metadata.yaml\"\n"
                + "tar -C \"$tmp\" -czf \"$tmp/metadata.tar.gz\" metadata.yaml\n"
                + ServerPrograms.INCUS.command() + " image import \"$tmp/metadata.tar.gz\" \"$tmp/rootfs.tar.gz\""
                + " --alias "
                + HostShell.quote(alias) + "\n";

            HostShell.Result imported = shell.run(script, HOST_TIMEOUT_SECONDS);

            if (!imported.ok()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("runtime_image_import_failed")
                    .withArg("name", description)
                    .withArg("reason", imported.text()));
            }
        } finally {
            deleteTree(context);
        }
    }

    /**
     * The shell lines that recreate a materialized context under {@code $tmp/ctx} on the
     * host: one base64 heredoc per file, so no path, mode or byte depends on the transport.
     */
    private static @NonNull String shipContext(@NonNull Path context) {

        StringBuilder script = new StringBuilder();

        try (var walk = Files.walk(context)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String relative = context.relativize(file).toString();
                String encoded = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
                script.append("mkdir -p \"$(dirname \"$tmp/ctx/")
                    .append(relative).append("\")\"\n")
                    .append("base64 -d > \"$tmp/ctx/").append(relative)
                    .append("\" <<'HOHEOF'\n").append(encoded).append("\nHOHEOF\n");
            }
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unreadable runtime image context "
                + context + ": " + unreadable.getMessage(), unreadable);
        }

        return script.toString();
    }

    // -- the packaged build context -------------------------------------------

    /** Packaged runtime changes must invalidate an otherwise unchanged artifact release. */
    public static @NonNull String contextFingerprint(@NonNull Row image) {
        return contextFingerprint(image.get(RuntimeImageModel.BUILD_CONTEXT),
            String.valueOf((Object) image.get(RuntimeImageModel.NAME)));
    }

    /**
     * The fingerprint of one packaged build context ({@code images/NAME}): what a built-in tagged by its content
     * (KerberosKdc.reference) is built as, so an edit of its context is a new image.
     *
     * @param name the image's name, for a refusal's words
     */
    public static @NonNull String contextFingerprint(@Nullable String declared, @NonNull String name) {
        return CONTEXT_IDENTITIES.computeIfAbsent(declared == null ? "" : declared, ignored -> {
            Path context = materializeContext(declared, name);
            try (var walk = Files.walk(context)) {
                MessageDigest digest = SecureTokens.sha256();
                for (Path path : walk.filter(Files::isRegularFile).sorted().toList()) {
                    digest.update(context.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                    digest.update(Files.readAllBytes(path));
                    digest.update((byte) 0);
                }
                return SecureTokens.hex(digest.digest());
            } catch (IOException failed) {
                throw new IllegalStateException("Unable to fingerprint packaged runtime", failed);
            } finally {
                deleteTree(context);
            }
        });
    }

    private static void pinStagedTimes(@NonNull Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.toList()) {
                Files.setLastModifiedTime(path, STAGED_TIME);
            }
        }
    }

    /**
     * Unpack this image's build context into a fresh temporary directory.
     *
     * AIDEV-NOTE: from the CLASSPATH, not from the working directory. The contexts ride
     * the server jar (build.gradle packs {@code images/} under {@code hohenheim-images/}),
     * so a deployed controller with no checkout beside it can still build; a jar cannot
     * list a directory, which is why the packaged manifest exists.
     *
     * @throws Violations {@code runtime_image_context_missing} when the image names a
     *         context nothing packaged
     */
    static @NonNull Path materializeContext(@NonNull Row image) {
        return materializeContext(image.get(RuntimeImageModel.BUILD_CONTEXT),
            String.valueOf((Object) image.get(RuntimeImageModel.NAME)));
    }

    /**
     * {@link #materializeContext(Row)} of a declared context, refused in words naming the image {@code name}: also the
     * packaged context of an image built without a runtime image row (BorgImage).
     */
    public static @NonNull Path materializeContext(@Nullable String context, @NonNull String name) {

        if (context == null || context.isBlank()) {
            throw Violations.ofForm(contextMissing(name, "no build context declared"));
        }

        String prefix = context.trim();
        if (prefix.startsWith("images/")) {
            prefix = prefix.substring("images/".length());
        }
        if (!prefix.endsWith("/")) {
            prefix = prefix + "/";
        }

        // AIDEV-NOTE: a file at the ROOT of images/ is SHARED and lands in every context
        // (images/README.md declares the convention). That is what lets the Incus lane's
        // hohenheim-init exist once instead of once per Dockerfile, while a Docker build
        // context still cannot reach outside itself.
        List<String> entries = new ArrayList<>();
        List<String> shared = new ArrayList<>();

        for (String entry : manifest()) {
            if (entry.startsWith(prefix)) {
                entries.add(entry);
            } else if (!entry.contains("/") && !"manifest.txt".equals(entry)) {
                shared.add(entry);
            }
        }

        if (entries.isEmpty()) {
            throw Violations.ofForm(contextMissing(name, "no packaged files under " + prefix));
        }

        Path directory = null;

        try {
            directory = Files.createTempDirectory("hohenheim-runtime-image-");
            for (String entry : shared) {
                copyResource(entry, directory.resolve(entry));
            }
            for (String entry : entries) {
                copyResource(entry, directory.resolve(entry.substring(prefix.length())));
            }
            pinStagedTimes(directory);
        } catch (IOException failed) {
            if (directory != null) {
                deleteTree(directory);
            }
            throw Violations.ofForm(contextMissing(name, String.valueOf(failed.getMessage())));
        }

        return directory;
    }

    /** The packaged relative paths of every runtime-image context file. */
    static @NonNull List<String> manifest() {

        List<String> entries = new ArrayList<>();

        try (InputStream in = resource("manifest.txt")) {
            if (in == null) {
                return entries;
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    entries.add(trimmed);
                }
            }
        } catch (IOException unreadable) {
            Blast.log("RUNTIME IMAGE: the packaged manifest is unreadable -",
                unreadable.getMessage());
        }

        return entries;
    }

    /** Write one packaged entry to disk, creating the parents it needs. */
    private static void copyResource(@NonNull String entry, @NonNull Path target)
            throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (InputStream in = resource(entry)) {
            if (in == null) {
                throw new IOException("packaged entry vanished: " + entry);
            }
            Files.write(target, in.readAllBytes());
        }
    }

    private static @Nullable InputStream resource(@NonNull String relative) {
        return RuntimeImages.class.getClassLoader()
            .getResourceAsStream(RESOURCE_ROOT + relative);
    }

    private static @NonNull Microcopy contextMissing(@NonNull Row image,
                                                     @NonNull String reason) {
        return contextMissing(String.valueOf((Object) image.get(RuntimeImageModel.NAME)), reason);
    }

    private static @NonNull Microcopy contextMissing(@NonNull String name, @NonNull String reason) {
        return HohenheimMicrocopy.VIOLATIONS.of("runtime_image_context_missing")
            .withArg("name", name)
            .withArg("reason", reason);
    }

    private static int idOf(@NonNull Row image) {
        Integer id = image.get(RuntimeImageModel.ID);
        return id == null ? 0 : id;
    }

    /** Remove a materialized context; a leftover would keep a whole image tree on disk. */
    private static void deleteTree(@NonNull Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException failure) {
            Blast.log("RUNTIME IMAGE: could not clean up", directory.toString(),
                "-", failure.getMessage());
        }
    }
}
