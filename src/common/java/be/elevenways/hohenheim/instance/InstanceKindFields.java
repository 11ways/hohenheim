package be.elevenways.hohenheim.instance;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.MapEntries;
import be.elevenways.zenit.common.orm.field.NumberField;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The settings fields several instance kinds and resource-capped models share, each declared once with its key, type,
 * label and help.
 *
 * AIDEV-NOTE: a field belongs to the one schema it is added to ({@code Schema.addField} sets its parent), so every
 * factory builds a fresh field and a kind adds the ones it uses. The system container and VM kinds name an image ALIAS,
 * not a container image, so they declare their own field under {@link #IMAGE} with their own words.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class InstanceKindFields {

    /** The container image a workload runs; the Incus kinds store their image alias under the same key. */
    public static final String IMAGE = "image";

    public static final String ENVIRONMENT_VARIABLES = "environment_variables";

    /** The memory ceiling in MiB an app may grow to, the cap its runtime enforces. */
    public static final String MEMORY_LIMIT_MB = "memory_limit_mb";

    /**
     * The memory in MiB an app is guaranteed, the amount its host books for it; absent, it books its maximum.
     *
     * AIDEV-NOTE: only the kinds whose amounts live in their settings map declare it; a managed database and a stack
     * service keep theirs in their own columns, which carry no reservation, so they book their maximum.
     */
    public static final String MEMORY_RESERVED_MB = "memory_reserved_mb";

    public static final String CPU_LIMIT = "cpu_limit";

    /**
     * The swap in MiB a container may use beyond its memory limit; 0 forbids swap, absent leaves its runtime's own
     * default (on Docker as much swap as its memory limit, on Incus none while a memory limit is set).
     */
    public static final String SWAP_LIMIT_MB = "swap_limit_mb";

    /**
     * The size in MiB of a Docker container's {@code /dev/shm}; absent keeps Docker's 64 MB. What it holds counts
     * inside the container's memory limit (shared memory is charged to its memory cgroup), so it is never above it.
     */
    public static final String SHM_SIZE_MB = "shm_size_mb";

    /**
     * Whether the app opens on its Play page: its console with the address players type and its live gauges.
     *
     * AIDEV-NOTE: a template declares it in its settings baseline, so every app made from it does; absent or anything
     * but true is the ordinary app page (fail closed), read through {@link #opensOnPlay} alone.
     */
    public static final String PLAY_PAGE = "play_page";

    /**
     * The console line that stops the app gracefully, set on the app itself; absent, its template's. A line typed into
     * its console that IS this command is a stop someone asked for, never a crash.
     */
    public static final String STOP_COMMAND = "stop_command";

    /** The seconds a stop gives the app to exit before it is killed, set on the app itself; absent, its template's. */
    public static final String STOP_GRACE = "stop_grace_seconds";

    /** The settings key of {@link #backupWhileRunning}. */
    public static final String BACKUP_WHILE_RUNNING = "backup_while_running";

    /** An app's command before each forward deploy, declared on the app and carried onto each release. */
    public static final String PRE_DEPLOY_COMMAND = "pre_deploy_command";

    /** That command's time limit in seconds, declared and carried the same way. */
    public static final String PRE_DEPLOY_TIMEOUT = "pre_deploy_timeout";

    /**
     * The seconds a workload is given to exit on its stop signal before SIGKILL, by every stop and by the halt of a
     * restart, where neither the app nor its template says otherwise.
     *
     * AIDEV-NOTE: the one home of the default: the stop lane reads it through WorkloadStop, and the grace's own help
     * ({@link #stopGraceHelp}) and the "Image from app" help name it as an argument, so no words can promise another
     * grace than the stop gives. Thirty seconds,
     * since a game server killed after ten lost its unsaved world (exit 137, a real server's finding 2026-11-28).
     */
    public static final int STOP_GRACE_SECONDS = 30;

    /**
     * The most processes a container may hold at once, so a fork bomb stays inside it. Absent, a Docker container holds
     * at most its server's default ({@code hohenheim.security.container_pids_limit}), which this may exceed, and an
     * Incus container as many as its server lets it.
     */
    public static final String PROCESS_LIMIT = "process_limit";

    /**
     * The least {@link #PROCESS_LIMIT} a write takes: measured on daystrom 2026-12-07, a booted debian/13 container
     * holds 14 processes doing nothing, and a command's own share is three quarters of the limit.
     */
    public static final int PROCESS_LIMIT_FLOOR = 64;

    /**
     * The most {@link #PROCESS_LIMIT} a write takes, the most a kernel's {@code pids.max} takes: one more fails the
     * container's start (Docker 29.10.2, 2026-12-24: "write .../pids.max: invalid argument").
     */
    public static final int PROCESS_LIMIT_CEILING = 4_194_304;

    private InstanceKindFields() {
    }

    public static @NonNull StringField image() {
        return image(HohenheimMicrocopy.HELP.of("image"));
    }

    /** @param help the kind's own words for its image, where the shared ones (a Dockerfile build) are false for it */
    public static @NonNull StringField image(@NonNull Microcopy help) {
        return StringField.builder().name(IMAGE)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image"))
            .help(help).build();
    }

    public static @NonNull StringMapField environmentVariables() {
        return StringMapField.builder(ENVIRONMENT_VARIABLES)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("environment_variables"))
            .help(HohenheimMicrocopy.HELP.of("environment_variables")).entries(keyValues()).secret().build();
    }

    /** @return the entry shape of a map of names to plain texts (variables, build arguments) */
    public static @NonNull MapEntries keyValues() {
        return MapEntries.keyedBy("key", HohenheimMicrocopy.HELP.of("map_entry_key"))
            .value("value", HohenheimMicrocopy.HELP.of("map_entry_value"));
    }

    public static @NonNull IntegerField memoryLimit() {
        return IntegerField.builder().name(MEMORY_LIMIT_MB)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("memory_limit"))
            .help(HohenheimMicrocopy.HELP.of("memory_limit")).byteSize(ByteUnit.MEGABYTE).build();
    }

    public static @NonNull IntegerField memoryReserved() {
        return IntegerField.builder().name(MEMORY_RESERVED_MB)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("memory_reserved"))
            .help(HohenheimMicrocopy.HELP.of("memory_reserved")).byteSize(ByteUnit.MEGABYTE).build();
    }

    /** @return the swap a container may use beyond its memory, empty by default ({@link #SWAP_LIMIT_MB}) */
    public static @NonNull IntegerField swapLimit() {
        return IntegerField.builder().name(SWAP_LIMIT_MB)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SWAP_LIMIT_MB))
            .help(HohenheimMicrocopy.HELP.of(SWAP_LIMIT_MB)).byteSize(ByteUnit.MEGABYTE).build();
    }

    /** @return the size of a Docker container's shared memory, empty by default ({@link #SHM_SIZE_MB}) */
    public static @NonNull IntegerField shmSize() {
        return shmSize(HohenheimMicrocopy.HELP.of(SHM_SIZE_MB));
    }

    /** @param help the kind's own words, where the shared ones (made anew as it is saved) are false for it */
    public static @NonNull IntegerField shmSize(@NonNull Microcopy help) {
        return IntegerField.builder().name(SHM_SIZE_MB)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SHM_SIZE_MB))
            .help(help).byteSize(ByteUnit.MEGABYTE).build();
    }

    public static @NonNull DoubleField cpuLimit() {
        return DoubleField.builder().name(CPU_LIMIT)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cpu_limit"))
            .help(HohenheimMicrocopy.HELP.of("cpu_limit")).build();
    }

    public static @NonNull EnumField consoleKind() {
        return ConsoleKind.fieldBuilder().inputName("console_mode")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("console_kind"))
            .help(HohenheimMicrocopy.HELP.of("console_kind")).build();
    }

    /** The ports a container publishes on its host, by name ({@link PublishedPort} reads and writes the values). */
    public static @NonNull StringMapField publishedPorts() {
        return publishedPorts(HohenheimMicrocopy.HELP.of("published_ports"));
    }

    /** {@link #publishedPorts()} of a workload of this isolation, its help saying where the ports listen in its words. */
    public static @NonNull StringMapField publishedPorts(@NonNull WorkloadIsolation isolation) {
        return publishedPorts(HohenheimMicrocopy.HELP.of("published_ports").withFilter("workload", isolation.token()));
    }

    private static @NonNull StringMapField publishedPorts(@NonNull Microcopy help) {
        return StringMapField.builder(PublishedPort.FIELD)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("published_ports")).help(help)
            .entries(PublishedPort.entries()).build();
    }

    /**
     * Whether only what {@link #listedPorts} lists reaches a workload on the local network; off, everything on that
     * network reaches every port of it.
     */
    public static @NonNull BooleanField onlyListed() {
        return BooleanField.builder(ListedPort.ONLY_LISTED)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(ListedPort.ONLY_LISTED))
            .help(HohenheimMicrocopy.HELP.of(ListedPort.ONLY_LISTED)).build();
    }

    /** What may reach a workload on the local network while {@link #onlyListed} is on, by name. */
    public static @NonNull StringMapField listedPorts() {
        return StringMapField.builder(ListedPort.FIELD)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(ListedPort.FIELD))
            .help(HohenheimMicrocopy.HELP.of(ListedPort.FIELD))
            .entries(ListedPort.entries()).build();
    }

    /** The SRV service a game address publishes for the game port, such as {@code minecraft}. */
    public static @NonNull StringField srvService() {
        return StringField.builder().name(PublishedPort.SRV_SERVICE)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("srv_service"))
            .help(HohenheimMicrocopy.HELP.of("srv_service")).build();
    }

    public static @NonNull BooleanField playPage() {
        return BooleanField.builder(PLAY_PAGE)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(PLAY_PAGE))
            .help(HohenheimMicrocopy.HELP.of(PLAY_PAGE)).build();
    }

    /** Whether the app's backups and snapshots copy its folders while it runs, off unless a person chooses it. */
    public static @NonNull BooleanField backupWhileRunning() {
        return BooleanField.builder(BACKUP_WHILE_RUNNING).defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(BACKUP_WHILE_RUNNING))
            .help(HohenheimMicrocopy.HELP.of(BACKUP_WHILE_RUNNING)).build();
    }

    public static @NonNull StringField stopCommand() {
        return StringField.builder().name(STOP_COMMAND)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("stop_command"))
            .help(HohenheimMicrocopy.HELP.of("stop_command")).build();
    }

    public static @NonNull IntegerField stopGrace() {
        return IntegerField.builder().name(STOP_GRACE).suffix("s")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("stop_grace_seconds"))
            .help(stopGraceHelp()).build();
    }

    /** @return the grace's help, an app's and a template's alike, naming the default it falls back to */
    public static @NonNull Microcopy stopGraceHelp() {
        return HohenheimMicrocopy.HELP.of("stop_grace_seconds").withArg("seconds", STOP_GRACE_SECONDS);
    }

    /** @return whether these settings declare the Play page ({@link #PLAY_PAGE}) */
    public static boolean opensOnPlay(@Nullable Map<String, ?> settings) {
        return settings != null && Boolean.TRUE.equals(settings.get(PLAY_PAGE));
    }

    /** @param vm whether the kind is a VM, the only one offered the VM-only origins */
    public static @NonNull EnumField imageOrigin(boolean vm) {
        return ImageOrigin.fieldBuilder(vm)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image_origin"))
            .help(HohenheimMicrocopy.HELP.of("image_origin")).build();
    }

    /**
     * Coerces every number setting the discriminator's schema declares to its field's type, as the settings form does.
     *
     * AIDEV-NOTE: zenit reads a stored settings number through {@code NumberField.toApp}, which throws on text, so a
     * "512" stored from an imported document would make its whole row unreadable. A writer of settings that skipped
     * the form (portability import of kind and variable settings, backup restore) passes them through here first; ""
     * reads as absent.
     *
     * @param settingsField the model's settings column, whose schema follows a sibling value (an instance kind, a
     *                      variable type)
     * @param discriminator that sibling value
     * @throws Violations naming the setting when a value is not a number
     */
    public static @NonNull Map<String, Object> typedNumbers(@NonNull SchemaField settingsField,
                                                            @NonNull String discriminator,
                                                            @NonNull Map<String, Object> settings) {
        Schema schema = settingsField.resolveSchemaForSiblingValue(discriminator);
        if (schema == null) {
            return settings;
        }
        Map<String, Object> typed = new LinkedHashMap<>(settings);
        schema.getFields().forEach((name, field) -> {
            if (field instanceof NumberField<?, ?> && typed.containsKey(name)) {
                typed.put(name, SubmittedValueCoercion.coerceFieldOrThrow(field, typed.get(name)));
            }
        });
        return typed;
    }

    /** @return the most processes a system container may hold at once, empty by default ({@link #PROCESS_LIMIT}) */
    public static @NonNull IntegerField processLimit() {
        return processLimit(HohenheimMicrocopy.HELP.of(PROCESS_LIMIT));
    }

    /** @param help the kind's own words: what empty means and when a change reaches its container */
    public static @NonNull IntegerField processLimit(@NonNull Microcopy help) {
        return IntegerField.builder().name(PROCESS_LIMIT)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(PROCESS_LIMIT))
            .help(help.withArg("least", PROCESS_LIMIT_FLOOR)).build();
    }
}
