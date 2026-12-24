package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.GeneratedInstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * THE comparison a deploy of a release-managed app makes before it answers that nothing changed: each thing a release
 * is made of, judged against the release that serves, and the words the answer names it by.
 *
 * AIDEV-NOTE: whatever Hohenheim says reaches an app "at its next deploy" is one of these, or a deploy leaves it out
 * and says nothing changed: on Gobelijn (2026-12-16, RUN66) AP26's folder VO18, declared after its release, stayed
 * unmounted behind "Nothing changed". That miss is older than the runtime images (RI1): the fast lane has compared the
 * source fingerprint alone since 2026-09-08, while the folders were resolved only when a release was made.
 * {@link #SETTINGS}, {@link #VARIABLES} and {@link #DATABASES} are judged together by that fingerprint
 * (ReleaseEngine.sourceIdentity: settings with their limits and runtime image, variables, secret files, database
 * links), the others here. ReleaseInputsVocabularyDriftTest holds every such promise of the microcopy to one of them.
 *
 * AIDEV-NOTE: {@link #CONFIG_FILES} was RL1's one promise "not established" (2026-12-16). Established 2026-12-17: no
 * release staged its app's config files at all (InstanceService.stageConfigFiles read the release's own rows), and a
 * deploy after config_file_set answered "Nothing changed". A release now stages them and records their digests; a
 * release made before records none, so an app holding config files reads as changed until its next release.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReleaseInputs {

    /**
     * One thing a release is made of.
     *
     * @param key   its stable name
     * @param words what a deploy's answer calls it
     */
    public record Input(@NonNull String key, @NonNull Microcopy words) {
    }

    /** Its settings, their limits and its runtime image included. */
    public static final Input SETTINGS = new Input("settings",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_settings"));

    /** Its variables and secret files, its environment's included. */
    public static final Input VARIABLES = new Input("variables",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_variables"));

    /** Its config files, each at its path: the digests its release recorded against the files the app holds now. */
    public static final Input CONFIG_FILES = new Input("config_files",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_config_files"));

    /** Its attached databases and the credentials they inject. */
    public static final Input DATABASES = new Input("databases",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_databases"));

    /** Its own folders, each at its mount path: what its release stored against what it declares now. */
    public static final Input FOLDERS = new Input("folders",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_folders"));

    /** The shared folders its container was made with. */
    public static final Input SHARED_FOLDERS = new Input("shared_folders",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_shared_folders"));

    /** The host ports its container was made on. */
    public static final Input HOST_PORTS = new Input("host_ports",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_host_ports"));

    /** Whether its container was made as a network's way out. */
    public static final Input NETWORK_ROLE = new Input("network_role",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_network_role"));

    /** The devices of its server its container was made with: a graphics card's files, its compute door, groups. */
    public static final Input DEVICES = new Input("devices",
        HohenheimMicrocopy.DEPLOYMENTS.of("release_input_devices"));

    /** Every input, in the order a deploy's answer names them. */
    public static final List<Input> ALL = List.of(SETTINGS, VARIABLES, CONFIG_FILES, DATABASES, FOLDERS, SHARED_FOLDERS,
        HOST_PORTS, NETWORK_ROLE, DEVICES);

    /** The inputs of how the serving container was made, each with the words its remake tells (InstanceService). */
    private static final Map<Input, Microcopy> MADE_AGAIN = madeAgain();

    private ReleaseInputs() {
    }

    private static @NonNull Map<Input, Microcopy> madeAgain() {
        Map<Input, Microcopy> made = new LinkedHashMap<>();
        made.put(SHARED_FOLDERS, InstanceService.MADE_AGAIN_FOLDERS);
        made.put(HOST_PORTS, InstanceService.MADE_AGAIN_PORTS);
        made.put(NETWORK_ROLE, InstanceService.MADE_AGAIN_GATEWAY);
        made.put(DEVICES, InstanceService.MADE_AGAIN_DEVICES);
        return made;
    }

    /** The digest of a config file whose content could not be read: never one a release recorded. */
    static final String NOT_KNOWN = "not known";

    /** @return the words naming every input, as a list: what a deploy that changed nothing compared */
    public static @NonNull Microcopy compared() {
        return wordsOf(ALL);
    }

    /** @return the words naming {@code inputs}, as a list */
    public static @NonNull Microcopy wordsOf(@NonNull List<Input> inputs) {
        return Microcopy.list(inputs.stream().map(Input::words).toList());
    }

    /**
     * The inputs beside its source in which {@code serving} differs from what the application's records declare now,
     * read from the records alone: what a screen asking whether a change is live yet reads (ApplicationReleases
     * .configPending), where asking the daemon how each container was made is no read to make per listed app.
     *
     * AIDEV-NOTE: which input is said where (LE6, 2026-12-17). Settings, variables and databases: the source
     * fingerprint, here (configPending) and in a deploy alike. Config files, folders and devices: what the release
     * recorded against the records now, here and in a deploy alike; a release made before it recorded them records
     * none, so an app holding some reads as changed until its next release. Shared folders: the daemon's to tell a
     * deploy, and their own notice from the records (SharedFolders.waits, AppHealth). Host ports and the network role:
     * the daemon's alone; neither changes by an operator's act on an application (its release publishes one loopback
     * port the daemon picks, and only a Docker container app is a network's way out, GatewayRole), so no record
     * tells them and only an older build's container differs, which a deploy repairs.
     *
     * @return empty when none differs
     */
    public static @NonNull List<Input> changedInRecords(int applicationId, @NonNull Row serving) {
        return changedInRecords(applicationId, serving, () -> InstanceDevices.madeWithOf(applicationId));
    }

    /**
     * {@link #changedInRecords(int, Row)} with what a container of the application made now is given of its server's
     * devices asked of {@code devicesNow}, which a page of apps reads once for all of them
     * (InstanceDevices.madeWithAmong).
     */
    public static @NonNull List<Input> changedInRecords(int applicationId, @NonNull Row serving,
                                                        @NonNull Supplier<Map<String, String>> devicesNow) {
        return changedInRecords(serving, configFileDigests(applicationId),
            InstanceVolumes.declaredMounts(applicationId), devicesNow.get());
    }

    /**
     * {@link #changedInRecords(int, Row)} over what the application's records declare now, read by the caller: a page
     * of apps reads its config files, folders and devices once for all of them
     * (ApplicationReleases.configPendingAmong).
     *
     * @param configFiles its config files' digests ({@link #configFileDigests})
     * @param mounts      its declared folders' mounts (InstanceVolumes.declaredMounts)
     * @param devicesNow  what a container of it made now is given of its server's devices
     */
    public static @NonNull List<Input> changedInRecords(@NonNull Row serving, @NonNull Map<String, String> configFiles,
                                                        @NonNull Map<String, String> mounts,
                                                        @NonNull Map<String, String> devicesNow) {
        Map<String, Object> made = InstanceModel.settingsOf(serving);
        List<Input> changed = new ArrayList<>();
        if (configFiles.containsValue(NOT_KNOWN)
                || !EnvVars.toMap(made.get(ApplicationReleases.CONFIG_FILE_DIGESTS)).equals(configFiles)) {
            changed.add(CONFIG_FILES);
        }
        if (!EnvVars.toMap(made.get(ApplicationReleases.VOLUME_MOUNTS)).equals(mounts)) {
            changed.add(FOLDERS);
        }
        if (!sameDevices(EnvVars.toMap(made.get(ApplicationReleases.DEVICE_FILES)), devicesNow)) {
            changed.add(DEVICES);
        }
        return changed;
    }

    /**
     * The inputs beside its source somebody changed since an application was rolled back to {@code serving}, over what
     * its records declare now.
     *
     * AIDEV-NOTE: its config files and folders are judged by the release the roll back rejected, the last one made of
     * the app's records: judged by the older one that serves again, a file changed between the two releases read as a
     * change nobody made. Its devices are judged by the one that serves, which was given them at the roll back.
     *
     * @param rejected the release rolled back from
     * @return empty when nothing changed since
     */
    static @NonNull List<Input> changedSinceRollback(@NonNull Row serving, @NonNull Row rejected,
                                                     @NonNull Map<String, String> configFiles,
                                                     @NonNull Map<String, String> mounts,
                                                     @NonNull Map<String, String> devicesNow) {
        List<Input> changed = changedInRecords(rejected, configFiles, mounts, devicesNow);
        changed.remove(DEVICES);
        if (changedInRecords(serving, configFiles, mounts, devicesNow).contains(DEVICES)) {
            changed.add(DEVICES);
        }
        return changed;
    }

    /**
     * @return whether a release made with {@code made} is made as one made now with {@code now}: the same device
     *         files, each in the same group where both reads named one; a group a read did not name ("") is not
     *         known, so it tells no change
     */
    private static boolean sameDevices(@NonNull Map<String, String> made, @NonNull Map<String, String> now) {
        if (!made.keySet().equals(now.keySet())) {
            return false;
        }
        for (Map.Entry<String, String> file : now.entrySet()) {
            String before = made.get(file.getKey());
            if (!before.isEmpty() && !file.getValue().isEmpty() && !before.equals(file.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * The application's config files by path, each a keyed digest of its mode and the content it is staged with
     * ({@link SpecSnapshots#fingerprint}), never the content: what a release made now records it was staged with.
     *
     * AIDEV-NOTE: a generated file (a handed certificate's chain and key) stores no content: it is digested by what it
     * renders now (GeneratedInstanceFiles.rendered), so a renewal is a change a deploy releases. One that cannot be
     * rendered is digested as {@link #NOT_KNOWN}, which no release records, so it reads as changed, never as live.
     *
     * @return sorted by path, empty when it holds none
     */
    public static @NonNull Map<String, String> configFileDigests(int applicationId) {
        return configFileDigestsAmong(List.of(applicationId)).getOrDefault(applicationId, new TreeMap<>());
    }

    /**
     * {@link #configFileDigests} of several applications at once, their files in one read.
     *
     * @return per application holding any, its digests sorted by path; one holding none is absent
     */
    public static @NonNull Map<Integer, Map<String, String>> configFileDigestsAmong(
            @NonNull Collection<Integer> applicationIds) {
        Map<Integer, Map<String, String>> digests = new HashMap<>();
        if (applicationIds.isEmpty()) {
            return digests;
        }
        for (Row file : Models.get(InstanceFileModel.class).find()
                .where(InstanceFileModel.INSTANCE_ID.in(new ArrayList<>(applicationIds))).all()) {
            Map<String, String> of = digests.computeIfAbsent(file.get(InstanceFileModel.INSTANCE_ID),
                id -> new TreeMap<>());
            String path = String.valueOf((Object) file.get(InstanceFileModel.CONTAINER_PATH));
            String rendered;
            try {
                rendered = GeneratedInstanceFiles.rendered(file);
            } catch (RuntimeException unreadable) {
                of.put(path, NOT_KNOWN);
                continue;
            }
            of.put(path, SpecSnapshots.fingerprint(Objects.requireNonNullElse(file.get(InstanceFileModel.MODE), "")
                + "\n" + (rendered != null ? rendered : Objects.requireNonNullElse(file.get(InstanceFileModel.CONTENT),
                    ""))));
        }
        return digests;
    }

    /**
     * The inputs beside its source in which {@code serving} differs from a release made of the application now.
     *
     * AIDEV-NOTE: a daemon that cannot tell how the running container was made answers every input of the container
     * as changed: a deploy then releases, health-gated, rather than claim nothing changed on no evidence.
     *
     * @param containerRuns whether its container runs, so how it was made counts; one that does not is made anew from
     *                      its release's spec by the deploy that starts it
     * @return empty when none differs
     */
    public static @NonNull List<Input> changedBeyondSource(int applicationId, @NonNull Row serving,
                                                           boolean containerRuns) {
        List<Input> changed = new ArrayList<>(changedInRecords(applicationId, serving));
        if (!containerRuns) {
            return changed;
        }
        List<Microcopy> otherwise;
        try {
            otherwise = new InstanceService().madeOtherwiseThanDeclared(serving.get(InstanceModel.ID));
        } catch (IOException | RuntimeException unknown) {
            Blast.log("RELEASE: how the container of release", serving.get(InstanceModel.ID),
                "was made could not be read; judged changed -", unknown.getMessage());
            MADE_AGAIN.keySet().stream().filter(input -> !changed.contains(input)).forEach(changed::add);
            return changed;
        }
        MADE_AGAIN.forEach((input, told) -> {
            if (!changed.contains(input) && otherwise.stream().anyMatch(words -> told.key().equals(words.key()))) {
                changed.add(input);
            }
        });
        return changed;
    }

    /** @return the inputs' keys, comma-separated: how a release's step log names them */
    static @NonNull String keysOf(@NonNull List<Input> inputs) {
        return inputs.stream().map(Input::key).collect(Collectors.joining(", "));
    }
}
