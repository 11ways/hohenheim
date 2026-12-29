package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.util.CommandWords;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.key.IdentityKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.PathField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.validation.validator.Range;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The AUTHORED half of a deployed app: source, build, runtime image, variables, volumes,
 * declared port and retention. It is never itself a container -- each deploy generates a
 * {@code hohenheim:release} instance, and this record's status reflects its serving one.
 *
 * AIDEV-NOTE: two records, not one. The thing an operator
 * EDITS must stay editable while an immutable per-deploy container keeps serving and one
 * retired container stays available for rollback; folding them into one record is what
 * would make "edit the app" and "the release that is running" the same row, and there is
 * no shape in which that is true during a gated swap.
 *
 * AIDEV-NOTE: {@link #runtimeFor}/{@link #specFor} refuse by name PERMANENTLY -- the
 * release engine ({@code ApplicationReleases}/{@code ReleaseEngine}, re-keyed here)
 * builds specs for the generated release instances; this record never
 * has a driver of its own.
 */
public final class ApplicationKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("application");
    // Its release builds a Dockerfile or a buildpack, so no build command (nor its build-only environment) is ever
    // run: the source offers its preview lane and the folder the build reads as its context.
    public static final Schema SETTINGS_SCHEMA = GitSourceSchema.addTo(new Schema(),
        EnumSet.of(GitSourceSchema.Offer.PREVIEWS, GitSourceSchema.Offer.BUILD_CONTEXT));

    /**
     * A prebuilt image to release instead of building one.
     *
     * AIDEV-NOTE: an application does not have to be git-sourced. Naming an image here gets
     * the SAME health-gated swap, digest pin and rollback as a built one -- the difference is
     * only where the artifact comes from. {@code docker_container} stays the kind for a
     * one-off container that wants none of that; this is for a released one.
     */
    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(InstanceKindFields.image());

    public static final StringField TAG = SETTINGS_SCHEMA.addField(
        StringField.builder().name("tag").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image_tag"))
            .help(HohenheimMicrocopy.HELP.of("image_tag")).build());

    /** Which builder a checkout is built with; Nixpacks emits a Dockerfile, then one lane. */
    public static final EnumField BUILDER = SETTINGS_SCHEMA.addField(
        EnumField.builder("builder")
            .value(BuildOperationModel.KIND_DOCKERFILE, "Dockerfile",
                HohenheimMicrocopy.BUILDER_KIND.of(BuildOperationModel.KIND_DOCKERFILE))
            .value(BuildOperationModel.KIND_NIXPACKS, "Nixpacks (buildpack)",
                HohenheimMicrocopy.BUILDER_KIND.of(BuildOperationModel.KIND_NIXPACKS))
            .defaultValue(BuildOperationModel.KIND_DOCKERFILE)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("builder"))
            .help(HohenheimMicrocopy.HELP.of("builder"))
            .build());

    /** Path to the Dockerfile within the checkout. */
    public static final StringField DOCKERFILE = SETTINGS_SCHEMA.addField(
        PathField.builder().name("dockerfile")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("dockerfile"))
            .help(HohenheimMicrocopy.HELP.of("dockerfile")).build());

    // AIDEV-NOTE: BUILD-time arguments, and deliberately a SEPARATE field from
    // ENVIRONMENT_VARIABLES rather than a reuse of it. The runtime environment carries the
    // workload's secrets (database credentials, API keys) and a sandboxed build never sees
    // it -- the separation is what makes "my build log leaked my database password"
    // structurally impossible. Values here DO reach the build, and a Dockerfile ARG ends up
    // in the image's history, so this field is not a secret channel either.
    public static final StringMapField BUILD_ARGUMENTS = SETTINGS_SCHEMA.addField(
        StringMapField.builder("build_arguments")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("build_arguments"))
            .help(HohenheimMicrocopy.HELP.of("build_arguments")).entries(InstanceKindFields.keyValues()).build());

    public static final IntegerField CONTAINER_PORT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("container_port")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_port"))
            .help(HohenheimMicrocopy.HELP.of("instance_container_port")).build());

    public static final StringField COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name("command")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_command"))
            .help(HohenheimMicrocopy.HELP.of("container_command")).validator(CommandWords::refuseUnbalanced).build());

    public static final StringField WORKDIR = SETTINGS_SCHEMA.addField(
        PathField.builder().name("workdir")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("workdir"))
            .help(HohenheimMicrocopy.HELP.of("app_workdir")).build());

    /**
     * Whether every release runs as the application's own user number ({@link WorkspaceUids}) instead of its image's
     * user, root for every runtime image.
     *
     * AIDEV-NOTE: off unless chosen, and chosen before the first deploy ({@link #requireRunUserKept}): an app that ran
     * as root holds files root owns, which its own user could not change, and a folder is only ever given to a uid at
     * its top (VolumeOperations.own), never walked. Measured on Daystrom 2026-12-16 (Docker, Btrfs and a mergerfs
     * join): a release runs as uid 0, gid 0, its shared folders' groups and umask 0022, with the service
     * capabilities; as its own user it holds no capability, and in a shared folder its files land as that user, in
     * the folder's group and group-writable by the folder's set-group bit and default ACL, so a second app and the
     * folder's SFTP files arm edit, rename and delete them. A directory without both (an adopted pool's top folder)
     * gives a new file the writer's group 0 and mode 0644 whoever writes: that is the folder's to repair.
     */
    public static final BooleanField RUNS_AS_OWN_USER = SETTINGS_SCHEMA.addField(
        BooleanField.builder("runs_as_own_user").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("runs_as_own_user"))
            .help(HohenheimMicrocopy.HELP.of("runs_as_own_user")).build());
    /** Path the release health gate probes before a candidate may take traffic. */
    public static final StringField HEALTH_PATH = SETTINGS_SCHEMA.addField(
        StringField.builder().name("health_path")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("health_path"))
            .help(HohenheimMicrocopy.HELP.of("health_path")).build());

    // secret(): redacted on derived surfaces, masked in forms, kept on blank submit.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    /**
     * RETIRED: the release engine keeps exactly one release besides the serving one (its one-step rollback target), so
     * this number never chose anything.
     *
     * AIDEV-NOTE: kept DECLARED, the poll_interval way (GitSourceSchema), so a stored value still reads and an API
     * request still sending settings.keep_releases is still accepted (the settings schema is closed-world); visible in
     * NO edit view, so no form offers a setting that does nothing.
     */
    public static final IntegerField KEEP_RELEASES = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("keep_releases").defaultValue(2)
            .validator(Range.of(1, 10))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("keep_releases"))
            .help(HohenheimMicrocopy.HELP.of("keep_releases"))
            .attribute(FieldAttributes.VISIBLE_IN, EnumSet.noneOf(EditView.class)).build());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    /** The shortest and longest time a pre-deploy command may be given, and what an empty field gives it. */
    public static final int PRE_DEPLOY_TIMEOUT_MIN = 10;
    public static final int PRE_DEPLOY_TIMEOUT_MAX = 1800;
    public static final int PRE_DEPLOY_TIMEOUT_DEFAULT = 300;

    /** The bounds of an app's own drain window. */
    public static final int DRAIN_SECONDS_MIN = 0;
    public static final int DRAIN_SECONDS_MAX = 600;

    /**
     * A command run once in a one-shot container of the new release before each forward deploy (a migration).
     *
     * AIDEV-NOTE: carried onto the release by ApplicationReleases.desiredSettings, so editing only this makes the
     * next deploy a new release that runs it; ReleaseEngine runs it for a forward release only, never a rollback, a
     * restore, a reuse, a preview or a restart. Never {{KEY}}-substituted (InstanceVariables substitutes command and
     * cloud_init only): the variables reach it through the environment.
     */
    public static final StringField PRE_DEPLOY_COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name(InstanceKindFields.PRE_DEPLOY_COMMAND)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("pre_deploy_command"))
            .help(HohenheimMicrocopy.HELP.of("pre_deploy_command")).validator(CommandWords::refuseUnbalanced).build());

    public static final IntegerField PRE_DEPLOY_TIMEOUT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name(InstanceKindFields.PRE_DEPLOY_TIMEOUT).suffix("s")
            .validator(Range.of(PRE_DEPLOY_TIMEOUT_MIN, PRE_DEPLOY_TIMEOUT_MAX))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("pre_deploy_timeout"))
            .help(HohenheimMicrocopy.HELP.of("pre_deploy_timeout").withArg("min", PRE_DEPLOY_TIMEOUT_MIN)
                .withArg("max", PRE_DEPLOY_TIMEOUT_MAX).withArg("default", PRE_DEPLOY_TIMEOUT_DEFAULT))
            .build());

    /**
     * How long the superseded release keeps running after a switch, for this app alone.
     *
     * AIDEV-NOTE: read off the APPLICATION when the drain is scheduled (ReleaseEngine.scheduleDrain), never carried
     * onto the release: no lock is held during the window, and a newer operation, a Stop or boot recovery still ends
     * it early. Empty means the installation's releases.drain_seconds.
     */
    public static final IntegerField DRAIN_SECONDS = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("drain_seconds").suffix("s")
            .validator(Range.of(DRAIN_SECONDS_MIN, DRAIN_SECONDS_MAX))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("drain_seconds"))
            .help(HohenheimMicrocopy.HELP.of("drain_seconds").withArg("min", DRAIN_SECONDS_MIN)
                .withArg("max", DRAIN_SECONDS_MAX))
            .build());

    /**
     * Which console every release's primary process gets; copied onto each release's
     * settings by {@code ApplicationReleases}. {@link ConsoleKind} is the vocabulary's home.
     */
    public static final EnumField CONSOLE_KIND = SETTINGS_SCHEMA.addField(InstanceKindFields.consoleKind());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /** Where its running release comes back after its server started ({@link StartOrder}). */
    public static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());

    /** The wait after its release came up before the next app starts ({@link StartOrder}). */
    public static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());

    /** The most task sandboxes the app's declaration asks to hold at once; none or 0 asks none. */
    public static final IntegerField SANDBOXES = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("sandboxes").validator(Range.of(0, 50))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandboxes"))
            .help(HohenheimMicrocopy.HELP.of("sandboxes")).build());

    /** The memory all its sandboxes together may hold, as the declaration asks it. */
    public static final IntegerField SANDBOX_MEMORY_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("sandbox_memory_mb").validator(Range.of(0, 65536)).suffix("MB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_memory_total_mb"))
            .help(HohenheimMicrocopy.HELP.of("sandbox_memory_total_mb")).build());

    /**
     * The images of the installation's list the app's sandboxes may run, one per line, by name and tag; empty: every
     * image of the list. It can only narrow that list.
     */
    public static final StringField SANDBOX_IMAGES = SETTINGS_SCHEMA.addField(
        StringField.builder().name("sandbox_images")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_images"))
            .help(HohenheimMicrocopy.HELP.of("sandbox_images")).build());

    /**
     * The declared fact: an operator's allowance of the app (TenantWrites keeps it the operator's), never part of what
     * a release is made from (ReleaseEngine's source fingerprint leaves it out), so changing one makes no release.
     */
    public static final IdentityKey<Boolean> OPERATOR_ALLOWANCE = IdentityKey.create("hohenheim_operator_allowance");

    /**
     * The most sandboxes an operator allows the app at once.
     *
     * AIDEV-NOTE: the app gets the lower of what it asks and what this allows (SandboxBudget), so a declaration never
     * grants itself more than the operator's word; empty or 0 allows none, which is how every app ships.
     */
    public static final IntegerField SANDBOXES_ALLOWED = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("sandboxes_allowed").validator(Range.of(0, 50))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandboxes_allowed"))
            .help(HohenheimMicrocopy.HELP.of("sandboxes_allowed")).attribute(OPERATOR_ALLOWANCE, true).build());

    /** The most memory an operator allows all the app's sandboxes together. */
    public static final IntegerField SANDBOX_MEMORY_ALLOWED_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("sandbox_memory_allowed_mb").validator(Range.of(0, 65536)).suffix("MB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_memory_allowed_mb"))
            .help(HohenheimMicrocopy.HELP.of("sandbox_memory_allowed_mb")).attribute(OPERATOR_ALLOWANCE, true)
            .build());

    /** The most computers an operator allows the app to hold, running or stopped; empty or 0 allows none. */
    public static final IntegerField COMPUTERS_ALLOWED = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("computers_allowed").validator(Range.of(0, 50))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("computers_allowed"))
            .help(HohenheimMicrocopy.HELP.of("computers_allowed")).attribute(OPERATOR_ALLOWANCE, true).build());

    /** The memory an operator allows the app's running computers together; a stopped computer holds none. */
    public static final IntegerField COMPUTER_MEMORY_ALLOWED_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("computer_memory_allowed_mb").validator(Range.of(0, 262144)).suffix("MB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("computer_memory_allowed_mb"))
            .help(HohenheimMicrocopy.HELP.of("computer_memory_allowed_mb")).attribute(OPERATOR_ALLOWANCE, true)
            .build());

    /** The root disk an operator allows all the app's computers together. */
    public static final IntegerField COMPUTER_DISK_ALLOWED_GB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("computer_disk_allowed_gb").validator(Range.of(0, 100000)).suffix("GB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("computer_disk_allowed_gb"))
            .help(HohenheimMicrocopy.HELP.of("computer_disk_allowed_gb")).attribute(OPERATOR_ALLOWANCE, true)
            .build());

    /** The largest root disk one computer of the app may have; empty or 0 leaves the total as the only bound. */
    public static final IntegerField COMPUTER_DISK_LARGEST_GB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("computer_disk_largest_gb").validator(Range.of(0, 100000)).suffix("GB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("computer_disk_largest_gb"))
            .help(HohenheimMicrocopy.HELP.of("computer_disk_largest_gb")).attribute(OPERATOR_ALLOWANCE, true)
            .build());

    /** The images of the installation's computer list the app's computers may run, one per line; empty: all. */
    public static final StringField COMPUTER_IMAGES_ALLOWED = SETTINGS_SCHEMA.addField(
        StringField.builder().name("computer_images_allowed")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("computer_images_allowed"))
            .help(HohenheimMicrocopy.HELP.of("computer_images_allowed")).attribute(OPERATOR_ALLOWANCE, true).build());

    /** The networks an operator allows the app's sandboxes on, one per line (internet); empty allows none. */
    public static final StringField SANDBOX_NETWORKS_ALLOWED = SETTINGS_SCHEMA.addField(
        StringField.builder().name("sandbox_networks_allowed")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sandbox_networks_allowed"))
            .help(HohenheimMicrocopy.HELP.of("sandbox_networks_allowed")).attribute(OPERATOR_ALLOWANCE, true)
            .build());

    /** What an operator allows all the app's own folders together, each counted at its size limit, in MB. */
    public static final IntegerField FOLDER_ALLOWED_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("folder_allowed_mb").validator(Range.of(0, 10_000_000)).suffix("MB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("folder_allowed_mb"))
            .help(HohenheimMicrocopy.HELP.of("folder_allowed_mb")).attribute(OPERATOR_ALLOWANCE, true).build());

    /** The largest size limit one folder of the app may have; empty or 0 leaves the total as the only bound. */
    public static final IntegerField FOLDER_LARGEST_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("folder_largest_mb").validator(Range.of(0, 10_000_000)).suffix("MB")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("folder_largest_mb"))
            .help(HohenheimMicrocopy.HELP.of("folder_largest_mb")).attribute(OPERATOR_ALLOWANCE, true).build());

    /**
     * The size of /dev/shm in its releases', previews' and pre-deploy command's containers, carried onto each as its
     * memory is ({@code ResourceLimits.carry}).
     */
    public static final IntegerField SHM_SIZE_MB = SETTINGS_SCHEMA.addField(
        InstanceKindFields.shmSize(HohenheimMicrocopy.HELP.of("application_shm_size")));

    /**
     * The most processes each of those containers may hold, carried the same way and stamped by {@code
     * ContainerHardening} also above the server's default; the last field, so the fields before it keep their places.
     */
    public static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(
        InstanceKindFields.processLimit(HohenheimMicrocopy.HELP.of("application_process_limit")));

    /** Whether its backups and snapshots copy its folders while it runs ({@link BackupWhileRunning}). */
    public static final BooleanField BACKUP_WHILE_RUNNING =
        SETTINGS_SCHEMA.addField(InstanceKindFields.backupWhileRunning());

    /**
     * The settings an operator alone writes, each declaring {@link #OPERATOR_ALLOWANCE}: the app's sandbox allowance.
     *
     * AIDEV-NOTE: a tenant's update cannot move them (TenantWrites freezes every settings member but the image's), a
     * tenant's create carrying one is refused (TenantWrites.refuseOperatorGuestSettings), and a restore or copy to a
     * new app drops them (InstanceBackups.restoreOpened): the allowance is the operator's word on one app. A move keeps
     * them, as it is the same app. "Operator" is a holder of the operator panel (HohenheimAccess.isAdmin); the
     * installation's sandbox limits and image list are settings of the admin access (HohenheimSettings.Sandboxes).
     */
    public static final List<Field<?, ?>> OPERATOR_SETTINGS = SETTINGS_SCHEMA.getFields().values().stream()
        .filter(field -> Boolean.TRUE.equals(field.getAttribute(OPERATOR_ALLOWANCE))).<Field<?, ?>>map(f -> f)
        .toList();

    /** @return whether the stored setting of that name is an operator's allowance ({@link #OPERATOR_ALLOWANCE}) */
    public static boolean isOperatorAllowance(@NonNull String name) {
        Field<?, ?> field = SETTINGS_SCHEMA.getFields().get(name);
        return field != null && Boolean.TRUE.equals(field.getAttribute(OPERATOR_ALLOWANCE));
    }

    /** @return whether the settings grant anything only an operator may grant: an operator setting not empty or 0 */
    public static boolean grantsOperatorSettings(@NonNull Map<String, ?> settings) {
        return !grantedOperatorSettings(settings).isEmpty();
    }

    /** @return the operator settings the settings grant (not empty or 0), in declaration order */
    public static @NonNull List<Field<?, ?>> grantedOperatorSettings(@NonNull Map<String, ?> settings) {
        List<Field<?, ?>> granted = new ArrayList<>();
        for (Field<?, ?> field : OPERATOR_SETTINGS) {
            Object value = settings.get(field.getName());
            String text = value == null ? "" : String.valueOf(value).trim();
            if (!text.isEmpty() && !"0".equals(text)) {
                granted.add(field);
            }
        }
        return granted;
    }

    /** @return the settings without the operator's own, a copy when it held any */
    public static @NonNull Map<String, Object> withoutOperatorSettings(@NonNull Map<String, Object> settings) {
        Map<String, Object> kept = new LinkedHashMap<>(settings);
        for (Field<?, ?> field : OPERATOR_SETTINGS) {
            kept.remove(field.getName());
        }
        return kept.size() == settings.size() ? settings : kept;
    }

    // What a reader of a running app comes to change -- its variables per lane, and where the
    // code comes from with how it builds, deploys and previews -- stays open; the build and
    // deploy details and the runtime ceilings all have defaults, so they fold under headers
    // that say what is inside. AIDEV-NOTE: declared after the fields -- Schema.addSection
    // validates membership against the fields declared so far.
    static {
        // The record's Configuration reads as its two decisions first: where the code comes from with how it
        // builds, deploys and previews, then the variables per lane. AIDEV-NOTE: source before variables
        // because this one schema also renders the CREATE form, where the repository is the
        // first decision and no variable can be meaningful yet.
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.open(HohenheimFormSections.SOURCE, List.of(
            GitSourceSchema.REPOSITORY_URL, GitSourceSchema.PROVIDER_ID, GitSourceSchema.REPOSITORY,
            GitSourceSchema.BRANCH, BUILDER.getName(),
            IMAGE.getName(), TAG.getName(), CONTAINER_PORT.getName(),
            GitSourceSchema.AUTO_DEPLOY, GitSourceSchema.PREVIEWS_ENABLED, GitSourceSchema.PREVIEW_BRANCHES)));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.open(HohenheimFormSections.VARIABLES,
            HohenheimMicrocopy.FORM_SECTION.of("variables_description"), List.of(
            ENVIRONMENT_VARIABLES.getName(), GitSourceSchema.PREVIEW_ENVIRONMENT_VARIABLES)));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.BUILD, List.of(
            GitSourceSchema.BUILD_DIRECTORY, DOCKERFILE.getName(), BUILD_ARGUMENTS.getName(),
            GitSourceSchema.BUILD_TIMEOUT, GitSourceSchema.SHALLOW_CLONE, GitSourceSchema.SUBMODULES)));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.DEPLOYMENT, List.of(
            GitSourceSchema.WEBHOOK_SECRET, GitSourceSchema.POLL_INTERVAL, HEALTH_PATH.getName(),
            PRE_DEPLOY_COMMAND.getName(), PRE_DEPLOY_TIMEOUT.getName(), DRAIN_SECONDS.getName(),
            KEEP_RELEASES.getName())));
        SETTINGS_SCHEMA.addSection(
            HohenheimFormSections.collapsed(HohenheimFormSections.RUNTIME, HohenheimFormSections.releaseLimitsNote(),
                List.of(MEMORY_RESERVED_MB.getName(), MEMORY_LIMIT_MB.getName(), SHM_SIZE_MB.getName(),
                    CPU_LIMIT.getName(), PROCESS_LIMIT.getName(), CONSOLE_KIND.getName(), COMMAND.getName(),
                    WORKDIR.getName(),
                    RUNS_AS_OWN_USER.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.serverStart());
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.backups());
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.SANDBOXES, List.of(
            SANDBOXES.getName(), SANDBOX_MEMORY_MB.getName(), SANDBOX_IMAGES.getName(), SANDBOXES_ALLOWED.getName(),
            SANDBOX_MEMORY_ALLOWED_MB.getName(), COMPUTERS_ALLOWED.getName(), COMPUTER_MEMORY_ALLOWED_MB.getName(),
            COMPUTER_DISK_ALLOWED_GB.getName(), COMPUTER_DISK_LARGEST_GB.getName(), COMPUTER_IMAGES_ALLOWED.getName(),
            SANDBOX_NETWORKS_ALLOWED.getName(), FOLDER_ALLOWED_MB.getName(), FOLDER_LARGEST_MB.getName())));
    }

    /** @return the pre-deploy command's time limit in seconds: the stored value clamped to its bounds, else 300 */
    public static int preDeployTimeoutSeconds(@NonNull Map<String, ?> settings) {
        Integer stored = RawValues.parsedInt(settings.get(PRE_DEPLOY_TIMEOUT.getName()));
        return stored == null ? PRE_DEPLOY_TIMEOUT_DEFAULT
            : Math.clamp(stored, PRE_DEPLOY_TIMEOUT_MIN, PRE_DEPLOY_TIMEOUT_MAX);
    }

    /**
     * @param installation the installation's {@code releases.drain_seconds}
     * @return the app's drain window in seconds, clamped to its bounds, so a stored out-of-range value can never hold a
     *         superseded release for longer; the installation's value when the app stores none
     */
    public static int drainSeconds(@NonNull Map<String, ?> settings, int installation) {
        Integer stored = RawValues.parsedInt(settings.get(DRAIN_SECONDS.getName()));
        return stored == null ? Math.max(0, installation) : Math.clamp(stored, DRAIN_SECONDS_MIN, DRAIN_SECONDS_MAX);
    }

    /** @return the user number every release of this application runs as, null when it runs as its image's user */
    public static @Nullable Integer runUserOf(@NonNull Row application) {
        return RawValues.isOn(InstanceModel.settingsOf(application), RUNS_AS_OWN_USER)
            ? WorkspaceUids.forInstance(application.get(InstanceModel.ID)) : null;
    }

    /**
     * Refuses a change of who an application runs as once it has run, a kind change onto this kind included.
     *
     * @param stored the record as stored before this save, null when it is gone
     * @throws Violations {@code application_run_user_kept} naming the application
     */
    public static void requireRunUserKept(@NonNull Row changed, @Nullable Row stored) {
        Integer id = changed.get(InstanceModel.ID);
        if (stored == null || id == null) {
            return;
        }
        boolean wasApplication = ID.toString().equals(stored.get(InstanceModel.KIND));
        boolean isApplication = ID.toString().equals(changed.get(InstanceModel.KIND));
        boolean before = wasApplication && RawValues.isOn(InstanceModel.settingsOf(stored), RUNS_AS_OWN_USER);
        boolean after = isApplication && RawValues.isOn(InstanceModel.settingsOf(changed), RUNS_AS_OWN_USER);
        if (before == after || (wasApplication && !hasRun(id))) {
            return;
        }
        throw Violations.ofField("settings." + RUNS_AS_OWN_USER.getName(), after,
            HohenheimMicrocopy.VIOLATIONS.of("application_run_user_kept").withArg("name",
                String.valueOf((Object) changed.get(InstanceModel.NAME))));
    }

    /** @return whether the application has a release or ever began one, so files it wrote may exist */
    private static boolean hasRun(int applicationId) {
        return !ApplicationReleases.ownedInstances(applicationId).isEmpty()
            || !ApplicationReleases.destroyedInstances(applicationId).isEmpty()
            || Models.get(ReleaseOperationModel.class).find().noCache()
                .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(ReleaseOperationModel.FOR_ID.eq(applicationId)).first() != null;
    }

    /**
     * An application never runs: each deploy generates a {@code hohenheim:release} instance
     * and this record's status reflects the one that serves.
     */
    @Override public boolean releaseManaged() { return true; }

    @Override public @NonNull Identifier typeId() { return ID; }

    /** Owns no container; its volumes are Hohenheim folders its releases bind. */
    @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override public @NonNull String getDisplayName() { return "Application"; }

    @Override public Icon getIcon() { return Icon.of("rocket"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.OWN_CODE; }

    @Override
    public @NonNull Microcopy madeFrom(@NonNull Map<String, Object> settings) {
        return InstanceKindHandler.madeFromCode(settings);
    }

    @Override public BadgeColor color() { return ColorHue.INDIGO; }

    @Override public Schema getSchema() { return SETTINGS_SCHEMA; }

    /**
     * What its first release will book, so placement picks a host that holds it. The record itself books nothing
     * ({@link #releaseManaged}); a later gated swap books its candidate beside the serving release, and is refused by
     * name (the serving release stays) when the host has no room for both.
     */
    @Override public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return ReleaseKind.DEFAULT_FOOTPRINT_MB;
    }

    /** Its declared volumes mount into every release; placement demands quota via the default. */
    @Override public boolean supportsVolumes() { return true; }

    /** Its releases are Docker containers, whose root holds no CAP_SYS_ADMIN to remount with (ContainerHardening). */
    @Override public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) { return true; }
    @Override public boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) { return true; }

    /** May name a runtime image as its build base; optional, unlike the workspace. */
    @Override public boolean usesRuntimeImage() { return true; }

    /** The serving release's published port is what a site's {@code instance} upstream serves. */
    @Override public boolean supportsSiteUpstream() { return true; }

    /**
     * Its releases are Docker containers, the one before beside the next while it drains: it shares a graphics card
     * and is given it at its next deploy.
     */
    @Override
    public @NonNull DeviceHolder deviceHolder() { return DeviceHolder.RELEASES; }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("application_owns_no_container"));
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("application_owns_no_container"));
    }

    /**
     * Its own user's when it runs as one ({@link #RUNS_AS_OWN_USER}): each folder itself is given to it. What a restore
     * or a move lands in one keeps its owners, the source's own user alone becoming this one
     * (InstanceVolumes.renumberAll).
     */
    @Override
    public @Nullable Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
        Row application = Models.get(InstanceModel.class).findById(instanceId);
        return application == null ? null : runUserOf(application);
    }
}
