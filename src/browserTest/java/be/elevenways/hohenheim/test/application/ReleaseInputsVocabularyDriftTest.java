package be.elevenways.hohenheim.test.application;

import be.elevenways.hohenheim.server.application.ReleaseInputs;
import be.elevenways.zenit.server.microcopy.CatalogVariant;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every word of Hohenheim that promises something reaches an app at its next deploy is held to what a deploy compares
 * ({@link ReleaseInputs}): a promise a deploy would leave out behind "Nothing changed" is the defect of Gobelijn's
 * VO18, so each is mapped to the input that carries it, or named as no promise to a release-managed app.
 *
 * AIDEV-NOTE: a new word promising a change "at its next deploy" fails here until it is mapped; a mapped one that no
 * longer promises it fails as stale. The last promise whose truth for a release was not established, an app's config
 * files, is carried by {@link ReleaseInputs#CONFIG_FILES} since 2026-12-17.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ReleaseInputsVocabularyDriftTest {

    /** What a promise of the shipped words reads like. */
    private static final Pattern PROMISE = Pattern.compile("\\bnext (deploy|release)\\b|\\bat deploy\\b",
        Pattern.CASE_INSENSITIVE);

    /** About a stack, a database server, an Incus guest, a game proxy or a kind whose deploy always makes it anew. */
    private static final String OTHER_KIND = "other_kind";

    /** Words about deploys that promise no change reaching an app. */
    private static final String NO_PROMISE = "no_promise";

    /** Each promise by scope and key, and the input of {@link ReleaseInputs#ALL} that carries it, or why none. */
    private static final Map<String, String> PROMISES = Map.ofEntries(
        entry("help.memory_reserved", ReleaseInputs.SETTINGS.key()),
        entry("form_section.limits_description", ReleaseInputs.SETTINGS.key()),
        entry("form_section.release_limits_description", ReleaseInputs.SETTINGS.key()),
        entry("help.application_shm_size", ReleaseInputs.SETTINGS.key()),
        entry("help.application_process_limit", ReleaseInputs.SETTINGS.key()),
        entry("app_health.runtime_image_newer_detail", ReleaseInputs.SETTINGS.key()),
        entry("hohenheim.mcp_tool_app_application_set", ReleaseInputs.SETTINGS.key()),
        entry("hohenheim.mcp_tool_app_static_site_set", ReleaseInputs.SETTINGS.key()),
        entry("environment_variable.delete_confirm", ReleaseInputs.VARIABLES.key()),
        entry("environment_variable.delete_confirm_named", ReleaseInputs.VARIABLES.key()),
        entry("form_section.variables_description", ReleaseInputs.VARIABLES.key()),
        entry("environment.variables_lead", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.reaches_at_deploy", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.variable_list_lead", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.variable_remove_lead", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.variable_saved", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.variable_removed", ReleaseInputs.VARIABLES.key()),
        entry("instance_variable.reaches_rest_at_deploy", ReleaseInputs.SETTINGS.key()),
        entry("help.app_environment", ReleaseInputs.VARIABLES.key()),
        entry("project.moved_in_app", ReleaseInputs.VARIABLES.key()),
        entry("project.moved_in_app_environment", ReleaseInputs.VARIABLES.key()),
        entry("capability.manage_instance_gift_refused", NO_PROMISE),
        entry("instance_snapshot.release_copies_over", NO_PROMISE),
        entry("hohenheim.set_instance_variable_description", ReleaseInputs.VARIABLES.key()),
        entry("hohenheim.unset_instance_variable_description", ReleaseInputs.VARIABLES.key()),
        entry("hohenheim.set_instance_variables_description", ReleaseInputs.VARIABLES.key()),
        entry("hohenheim.mcp_tool_variable_set", ReleaseInputs.VARIABLES.key()),
        entry("hohenheim.generate_instance_secret_description", ReleaseInputs.VARIABLES.key()),
        entry("help.sandboxes_allowed", ReleaseInputs.VARIABLES.key()),
        entry("instance_database.delete_confirm", ReleaseInputs.DATABASES.key()),
        entry("instance_database.destroy_confirm", ReleaseInputs.DATABASES.key()),
        entry("instance_database.lead", ReleaseInputs.DATABASES.key()),
        entry("database.change_password_hint", ReleaseInputs.DATABASES.key()),
        entry("database.change_password_confirm", ReleaseInputs.DATABASES.key()),
        entry("database.change_password_confirm_generic", ReleaseInputs.DATABASES.key()),
        entry("database.password_changed", ReleaseInputs.DATABASES.key()),
        entry("hohenheim.mcp_tool_app_database_set", ReleaseInputs.DATABASES.key()),
        entry("help.database_generate_password", ReleaseInputs.DATABASES.key()),
        entry("instance_volume.lead", ReleaseInputs.FOLDERS.key()),
        entry("hohenheim.create_volume_description", ReleaseInputs.FOLDERS.key()),
        entry("hohenheim.mcp_tool_volume_set", ReleaseInputs.FOLDERS.key()),
        entry("hohenheim.mcp_tool_config_file_set", ReleaseInputs.CONFIG_FILES.key()),
        entry("hohenheim.mcp_tool_app_certificate", ReleaseInputs.CONFIG_FILES.key()),
        entry("violations.certificate_hand_over_releases", ReleaseInputs.CONFIG_FILES.key()),
        entry("app_network.certificate_release_waits", ReleaseInputs.CONFIG_FILES.key()),
        entry("app_network.certificate_release_old", ReleaseInputs.CONFIG_FILES.key()),
        entry("app_network.certificate_release_old_unknown", ReleaseInputs.CONFIG_FILES.key()),
        entry("app_network.certificate_handed_next_deploy", ReleaseInputs.CONFIG_FILES.key()),
        entry("hohenheim.mcp_tool_app_device_set", ReleaseInputs.DEVICES.key()),
        entry("instance_device.arrives_next_deploy", ReleaseInputs.DEVICES.key()),
        entry("instance_device.waits_next_deploy", ReleaseInputs.DEVICES.key()),
        entry("instance_device.holder_release_containers", ReleaseInputs.DEVICES.key()),
        entry("stack.purge_volumes_hint", OTHER_KIND),
        entry("hohenheim.mcp_tool_app_docker_container_set", OTHER_KIND),
        entry("hohenheim.mcp_tool_power", OTHER_KIND),
        entry("instance.container_kept_its_image", OTHER_KIND),
        entry("hohenheim.mcp_tool_app_system_container_set", OTHER_KIND),
        entry("hohenheim.mcp_tool_app_vm_set", OTHER_KIND),
        entry("hohenheim.mcp_tool_app_workspace_set", OTHER_KIND),
        entry("hohenheim.mcp_tool_stack_volumes_purge", OTHER_KIND),
        entry("violations.stack_move_deployed", OTHER_KIND),
        entry("hohenheim.create_stack_service_description", OTHER_KIND),
        entry("hohenheim.change_stack_service_description", OTHER_KIND),
        entry("hohenheim.mcp_tool_stack_service_set", OTHER_KIND),
        entry("help.service_enabled", OTHER_KIND),
        entry("help.service_ports", OTHER_KIND),
        entry("help.service_depends_on", OTHER_KIND),
        entry("game_proxy_backend.told_written_later", OTHER_KIND),
        entry("violations.root_disk_grows_at_deploy", OTHER_KIND),
        entry("stack.reclaim_images_confirm", NO_PROMISE),
        entry("violations.release_no_rollback_target", NO_PROMISE),
        entry("runtime_image.delete_in_use", NO_PROMISE),
        entry("instance.drop_kept_release_confirm", NO_PROMISE),
        entry("hohenheim.drop_kept_release_description", NO_PROMISE),
        entry("hohenheim.workload_crash_looped", NO_PROMISE),
        entry("alert.crash_loop_body", NO_PROMISE),
        entry("help.runtime_image_enabled", NO_PROMISE),
        entry("hohenheim.mcp_tool_image_cleanup", NO_PROMISE));

    @Test
    void everyPromiseOfTheNextDeployIsAnInputADeployCompares() throws IOException {
        String json = Files.readString(Path.of("src/server/resources/META-INF/microcopy/en.json"));
        Set<String> promised = new TreeSet<>();
        for (CatalogVariant variant : ShippedCatalogs.parse(json, "en", "en.json")) {
            if (PROMISE.matcher(variant.getSource()).find()) {
                String scope = variant.getFilters().stream().filter(filter -> "scope".equals(filter.getName()))
                    .map(filter -> String.valueOf(filter.getValue())).findFirst().orElse("");
                promised.add(scope + "." + variant.getKey());
            }
        }

        // 1. Every shipped promise is mapped, and no mapped row has stopped promising.
        assertThat(promised).as("step 1: every word promising the next deploy is mapped")
            .containsExactlyInAnyOrderElementsOf(PROMISES.keySet());

        // 2. Every row names an input a deploy compares, or one of the declared reasons it is none.
        Set<String> inputs = ReleaseInputs.ALL.stream().map(ReleaseInputs.Input::key).collect(Collectors.toSet());
        Map<String, String> unknown = new TreeMap<>();
        PROMISES.forEach((promise, input) -> {
            if (!inputs.contains(input) && !Set.of(OTHER_KIND, NO_PROMISE).contains(input)) {
                unknown.put(promise, input);
            }
        });
        assertThat(unknown).as("step 2: THE ASSERTION, each promise is carried by an input of ReleaseInputs").isEmpty();
    }
}
