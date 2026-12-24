package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.SourceMarks;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.PathField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The instance kind a Docker SITE's running release lowers onto: an operator-authored,
 * reverse-proxied web workload behind the host proxy. The kind is the wiring half of
 * the canonical runtime-resource contract -- the APPLICATION record keeps the source,
 * the build, the variables and the volumes; the running container is an owned instance of
 * this kind, written exclusively by {@code ApplicationReleases} inside the GeneratedRows system scope
 * (a standalone create of this kind is refused, see ApplicationReleases.install).
 *
 * One DECLARED difference from {@code DockerContainerKind}, a workload-shape
 * declaration not reachable from any settings form: {@link #tenantAuthored()} is false
 * (operator tier, predates host admission). The network posture is
 * {@link NetworkPosture#PRIVATE} like every other tier: a
 * site release container gets its own policied network, which is also what makes
 * database env injection possible for applications (the container joins each attached
 * database's network as a second network, see {@code ApplicationReleases}). A site container
 * still on the old shared bridge migrates the moment its next release deploys -- the
 * release path replaces the container. Port shape is fixed: loopback/tcp/ephemeral
 * record-after -- the reverse proxy reaches the workload over 127.0.0.1, the world
 * cannot.
 */
public final class ReleaseKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("release");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /** Same measured profile as every other container authority (see DockerContainerKind). */
    public static final ContainerHardening.Profile HARDENING = ContainerHardening.SERVICE;

    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(InstanceKindFields.image());

    /**
     * The content-addressed ID of the build ApplicationReleases last ran (git-sourced
     * applications only). It exists so a NEW build is a visible settings change the convergence check
     * releases on, while an unchanged rebuild converges to the cached ID and rolls
     * nothing; with digest pinning {@code image} carries the same digest.
     */
    public static final StringField BUILT_IMAGE_ID = SETTINGS_SCHEMA.addField(
        StringField.builder().name("built_image_id").filterable(false).visibleIn(EditView.DETAIL).build());

    /**
     * The operator-spelled image reference {@code image} was resolved FROM
     * (image-sourced applications only): {@code image} pins the content-addressed digest the
     * release actually runs, this keeps the human-findable name. Never an identity.
     */
    public static final StringField IMAGE_REF = SETTINGS_SCHEMA.addField(
        StringField.builder().name("image_ref").filterable(false).visibleIn(EditView.DETAIL).build());

    /**
     * Identity of the SOURCE inputs this spec was resolved from (application settings with
     * build_context replaced by commit_sha) -- the release engine's convergence
     * discriminator. Matching it is what lets a converge of an unchanged
     * git-sourced application skip the sandbox build entirely.
     */
    public static final StringField SOURCE_FINGERPRINT = SETTINGS_SCHEMA.addField(
        StringField.builder().name("source_fingerprint").filterable(false).visibleIn(EditView.DETAIL).build());

    /** The values that fingerprint holds which Hohenheim moves by itself, as they were then (SourceMarks). */
    public static final StringMapField SOURCE_MARKS = SETTINGS_SCHEMA.addField(
        StringMapField.builder(SourceMarks.KEY).visibleIn(EditView.DETAIL).build());

    /**
     * The application's file secrets this release was staged with, by name, each a keyed digest of its value.
     *
     * AIDEV-NOTE: secret, so the stored spec snapshot keeps only a keyed fingerprint of each digest and a diff names a
     * changed file without any value or digest (SpecSnapshots).
     */
    public static final StringMapField FILE_SECRET_DIGESTS = SETTINGS_SCHEMA.addField(
        StringMapField.builder(ApplicationReleases.FILE_SECRET_DIGESTS).secret().visibleIn(EditView.DETAIL).build());

    /**
     * The application's config files this release was staged with, by path, each a keyed digest of its mode and
     * content (ReleaseInputs.configFileDigests), never the content: a diff names a file changed, given or taken away.
     */
    public static final StringMapField CONFIG_FILE_DIGESTS = SETTINGS_SCHEMA.addField(
        StringMapField.builder(ApplicationReleases.CONFIG_FILE_DIGESTS).visibleIn(EditView.DETAIL).build());

    /** The expiry of each certificate handed to its application, by folder (CertificateHandOvers.expiriesFor). */
    public static final StringMapField CERTIFICATE_EXPIRIES = SETTINGS_SCHEMA.addField(
        StringMapField.builder(ApplicationReleases.CERTIFICATE_EXPIRIES).visibleIn(EditView.DETAIL).build());

    /** The keyed digest of what its image was built from, for a release built from a repository. */
    public static final StringField BUILD_IDENTITY = SETTINGS_SCHEMA.addField(
        StringField.builder().name(ApplicationReleases.BUILD_IDENTITY).filterable(false).visibleIn(EditView.DETAIL)
            .build());

    /**
     * The device files of its server its container was made with, each with the server's group owning it, by number
     * ("" where the server's read named none): what the records compare with what the application holds now.
     */
    public static final StringMapField DEVICE_FILES = SETTINGS_SCHEMA.addField(
        StringMapField.builder(ApplicationReleases.DEVICE_FILES).visibleIn(EditView.DETAIL).build());

    /** The uploaded file a release of an application deployed from a file is laid over its runtime image from. */
    public static final StringField ARTIFACT_PATH = SETTINGS_SCHEMA.addField(
        StringField.builder().name(ApplicationReleases.ARTIFACT_PATH).filterable(false).visibleIn(EditView.DETAIL)
            .build());

    /** The runtime image a release of an uploaded file stands on (RuntimeImageBuilds.release). */
    public static final StringField RUNTIME_IMAGE_BASE = SETTINGS_SCHEMA.addField(
        StringField.builder().name(RuntimeImageBuilds.RELEASE_BASE).filterable(false).visibleIn(EditView.DETAIL)
            .build());

    /** Path the release health gate probes on the published port (default "/"). */
    public static final StringField HEALTH_PATH = SETTINGS_SCHEMA.addField(
        StringField.builder().name("health_path").filterable(false).build());

    /** The app's command before each forward deploy, copied per release; ReleaseEngine runs it, the release never. */
    public static final StringField PRE_DEPLOY_COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name(InstanceKindFields.PRE_DEPLOY_COMMAND).filterable(false).build());

    /** That command's time limit in seconds, copied per release when the app sets one. */
    public static final IntegerField PRE_DEPLOY_TIMEOUT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name(InstanceKindFields.PRE_DEPLOY_TIMEOUT).filterable(false).build());

    /** The user number its application runs as when it runs as its own user (ApplicationKind.RUNS_AS_OWN_USER). */
    public static final IntegerField RUN_USER = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name(ApplicationReleases.RUN_USER).filterable(false).visibleIn(EditView.DETAIL)
            .build());

    public static final StringField TAG = SETTINGS_SCHEMA.addField(
        StringField.builder().name("tag").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image_tag"))
            .help(HohenheimMicrocopy.HELP.of("image_tag")).build());

    public static final StringField COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name("command").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_command"))
            .help(HohenheimMicrocopy.HELP.of("container_command")).build());

    public static final StringField WORKDIR = SETTINGS_SCHEMA.addField(
        PathField.builder().name("workdir")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("workdir")).build());

    /** The application's declared console, copied per release by ApplicationReleases. */
    public static final EnumField CONSOLE_KIND = SETTINGS_SCHEMA.addField(InstanceKindFields.consoleKind());

    public static final IntegerField CONTAINER_PORT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("container_port").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_port"))
            .help(HohenheimMicrocopy.HELP.of("container_port")).build());

    // secret(): redacted on derived surfaces (revisions, activity), like every env map.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    // The APPLICATION's volume directories: host path -> container path, resolved by
    // ApplicationReleases.desiredSettings off the APPLICATION id and written onto every
    // release it generates. A rollback re-deploys whatever it stored, which is why specFor
    // mounts these paths verbatim instead of deriving them from this release's own id --
    // deriving is exactly what made a gated swap mount an empty volume.
    public static final StringMapField VOLUME_MOUNTS = SETTINGS_SCHEMA.addField(
        StringMapField.builder(ApplicationReleases.VOLUME_MOUNTS)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("volumes"))
            .help(HohenheimMicrocopy.HELP.of("volumes")).build());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /** The size of its container's /dev/shm, copied per release from its application. */
    public static final IntegerField SHM_SIZE_MB = SETTINGS_SCHEMA.addField(
        InstanceKindFields.shmSize(HohenheimMicrocopy.HELP.of("application_shm_size")));

    /** The most processes its container may hold, copied the same way; the last field, as a container's. */
    public static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(
        InstanceKindFields.processLimit(HohenheimMicrocopy.HELP.of("application_process_limit")));

    // A release is GENERATED per deploy: what a reader wants is what it runs, and the provenance
    // handles the release engine stamped (the file secret digests among them) are evidence, not
    // input. AIDEV-NOTE: each is visible in the read alone (EditView.DETAIL), the way a kind keeps a fact it records
    // out of every form a person types in (a template's settings offered them, 2026-12-18); the read heads them here.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.LIMITS,
            HohenheimFormSections.releaseLimitsNote(),
            List.of(MEMORY_RESERVED_MB.getName(), MEMORY_LIMIT_MB.getName(), SHM_SIZE_MB.getName(),
                CPU_LIMIT.getName(), PROCESS_LIMIT.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.MANAGED,
            List.of(BUILT_IMAGE_ID.getName(), IMAGE_REF.getName(), SOURCE_FINGERPRINT.getName(),
                FILE_SECRET_DIGESTS.getName(), RUN_USER.getName(), CONFIG_FILE_DIGESTS.getName(),
                CERTIFICATE_EXPIRIES.getName(), BUILD_IDENTITY.getName(), DEVICE_FILES.getName(),
                ARTIFACT_PATH.getName(), RUNTIME_IMAGE_BASE.getName(), SOURCE_MARKS.getName())));
    }

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** Its mounts are its application's Hohenheim folders, host paths, since the release engine was keyed to it. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override
    public @NonNull String getDisplayName() { return "Release"; }

    @Override
    public Icon getIcon() { return Icon.of("globe"); }

    @Override
    public BadgeColor color() { return ColorHue.CYAN; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public boolean tenantAuthored() { return false; }

    /** Written exclusively by {@code ApplicationReleases} inside the application scope. */
    @Override
    public boolean generatedOnly() { return true; }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return DockerInstanceRuntime.onHost(serverName, Egress.OPEN);
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        // AIDEV-NOTE: the keys are HOST PATHS under the volume root, minted from the
        // APPLICATION's id, and this method may never re-derive them from the release's own
        // handle -- that is the defect the site-keyed volumes were introduced to fix and
        // the re-key had to carry forward. A release mints a new instance row, so a mount
        // derived from it is empty on every gated swap.
        Map<String, String> binds = new LinkedHashMap<>();
        EnvVars.toMap(settings.get(ApplicationReleases.VOLUME_MOUNTS))
            .forEach((hostPath, path) -> {
                if (path != null && !path.isBlank()) {
                    binds.put(hostPath, path);
                }
            });
        // The application's shared folders as its use rows say now, never as a release stored them: a folder taken
        // away is not mounted again by a rollback (SharedFolders.mountsOf reads the application's uses).
        for (SharedFolders.Mount shared : SharedFolders.mountsOf(instanceId)) {
            InstanceVolumes.addMount(binds, shared.hostPath(), shared.containerPath());
        }

        Object port = settings.get("container_port");
        PortPublication publication = port instanceof Number number && number.intValue() > 0
            ? new PortPublication(number.intValue(), PortPublication.TCP, false, null, null)
            : null;

        return ContainerSettings.spec(instanceId, settings, defaultFootprintMb(settings), HARDENING)
            .workdir(trimmed(settings.get("workdir")))
            .runUser(RawValues.parsedInt(settings.get(RUN_USER.getName())))
            .binds(binds)
            // Its application's devices as its rows say now, never as a release stored them: a roll back's container
            // is made with the card the app holds, and the release before holds it beside the next while it drains.
            .deviceFiles(InstanceDevices.deviceFilesOf(instanceId))
            .publication(publication)
            .build();
    }

    /** What a release declaring no memory limit is booked and capped at. */
    public static final int DEFAULT_FOOTPRINT_MB = 512;

    /**
     * An application's lowered release container. It books like any other workload even though it
     * is operator-authored and skips the admission gate -- capacity is physics, not
     * authorization, and a host full of releases is full for tenants too.
     */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return DEFAULT_FOOTPRINT_MB;
    }
}
