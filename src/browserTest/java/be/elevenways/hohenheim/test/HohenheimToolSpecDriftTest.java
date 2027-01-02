package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ReleasedRouteClaimModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSetContract;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The assistant tools against their specification: every tool the Hohenheim connection holds is specified, and every
 * specified tool is held or named, with its reason, among the ones not built yet, so their count is read here, never
 * argued from memory; no former word or tool name answering still collides with a current one; and every tool, kind
 * and argument the board's words renamed (FO137) answers by its new name and by its old one, which says once what it is
 * called now, a retired name being refused with the name it has now.
 *
 * AIDEV-NOTE: {@link #SPECIFIED} IS the specification: the YAML it was once checked against
 * (scratch/2026-11-24-hohenheim-tools/spec, with its check.py) is no longer in the workspace (looked for 2026-12-15),
 * so a tool added, renamed or removed is one edit here, or a red. Every tool counts, the ones a key's scope admits
 * alone (own-account tools) included.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimToolSpecDriftTest extends HohenheimHttpTestBase {

    /** Every tool the specification holds, sorted. */
    static final List<String> SPECIFIED = List.of(
        "access_list_set", "access_log_read", "access_rule_move", "access_rule_set", "account_read", "account_reset",
        "account_set", "address_app_set", "address_clone", "address_dev_namespace_set", "address_files_move",
        "address_link_make", "address_passthrough_set", "address_pause", "address_ports_move", "address_proxy_set",
        "address_redirect_set", "address_restore", "address_revision_mark_set", "address_static_files_set",
        "address_stream_set", "api_key_set", "app_application_set", "app_certificate", "app_computer_backups_care", "app_computer_backups_set",
        "app_computer_key_set", "app_computer_line_make", "app_create_from_template",
        "app_database_set", "app_deploy_list", "app_device_set", "app_docker_container_set", "app_exec",
        "app_install_media_set", "app_kerberos",
        "app_link", "app_move", "app_network_read", "app_restore", "app_script_run", "app_static_site_set",
        "app_system_container_set", "app_vm_set", "app_webhook_set", "app_workspace_set", "back_up", "backup_restore",
        "backup_target_look", "backup_target_set",
        "ban_set", "build_hook_set", "certificate_order", "certificate_renew", "certificate_set", "certificate_sign",
        "config_file_set", "database_dump_restore", "database_move_to_shared", "database_server_set", "database_set",
        "delete", "delivery_retry", "deploy", "describe", "dev_handle_change", "dev_name_release", "dev_names_read",
        "dev_namespace_ensure", "dns_peer_set", "dns_record_list", "dns_record_set",
        "domain_import", "domain_queries_read", "domain_set", "domain_take_over", "environment_set", "file_delete",
        "file_move", "file_password_make", "file_read", "file_write", "game_address_set", "game_command",
        "git_connection_set", "history", "hostname_set", "image_cleanup", "linked_server_people_set", "list", "local_network_name_set",
        "local_network_set",
        "local_network_set_name_server", "logs", "mail_way_move", "mail_way_set", "network_app_set", "network_name_set",
        "network_set", "nfs_opening_make",
        "notification_channel_set", "notification_mark_read",
        "path_redirect_set", "person_reset", "person_set", "power", "preview_run", "project_address_set",
        "project_allowance_set", "project_look_set", "project_person_set", "project_set", "protected_path_set",
        "proxy_backend_set", "quota_set", "read", "request_upload_path", "role_set", "roll_back", "run_read",
        "runtime_image_set", "schedule_run", "schedule_set", "server_admission_set", "server_area_set",
        "server_brightness_set", "server_client_key_reset", "server_dyndns_set", "server_kerberos_set",
        "server_leftover_cleanup",
        "server_media_set", "server_pool_set", "server_programs_install", "server_screen_set", "server_set",
        "server_speed_set",
        "server_ssh_key_set", "server_trust", "server_updates_read", "server_updates_set",
        "session_end",
        "settings_apps_set", "settings_backups_set", "settings_blocking_set", "settings_brand_set",
        "settings_dns_set", "settings_general_set", "settings_https_set", "settings_installation_set",
        "settings_notifications_set", "settings_read", "settings_servers_set", "settings_signin_set",
        "settings_spam_set", "share_read", "share_set", "shared_folder_app_set", "shared_folder_set",
        "sign_in_provider_set", "snapshot_restore", "snapshot_set",
        "spam_client_set", "spam_key_set", "spam_reputation_read", "spam_sample_set", "spam_service_set",
        "spam_service_test", "spam_word_set", "speed_read", "ssh_key_set", "ssh_trap_read", "stack_service_set", "stack_set",
        "stack_volumes_purge", "task_run_end", "task_run_pause", "template_database_set", "template_export",
        "template_import", "template_set", "template_variable_set", "template_volume_set", "test", "traffic_read",
        "tv_link_end", "tv_link_set", "undo", "usage_read", "variable_set", "volume_move", "volume_set",
        "volume_split", "vpn_connection_set", "vpn_connection_test", "vpn_delete", "vpn_read", "vpn_set", "watch_set");

    /** What a row renames: a tool, or a kind of the one list; any other value is the tool whose argument it renames. */
    private static final String TOOL = "tool";
    private static final String KIND = "kind";

    /** A value no record has, so a call by a renamed argument is refused after its word is said. */
    private static final String NAMES_NOTHING = "ZZ999999";

    /**
     * Per word the board renamed: what it was, what it is, and what it names: a tool, a kind of the one list, or an
     * argument of the tool named. A call by the former name gives a value naming nothing, so no row writes anything.
     */
    static Stream<Arguments> renamed() {
        List<Arguments> rows = new ArrayList<>();
        for (String[] tool : new String[][] {{"site_app_set", "address_app_set"},
                {"site_static_files_set", "address_static_files_set"}, {"site_proxy_set", "address_proxy_set"},
                {"site_redirect_set", "address_redirect_set"}, {"site_stream_set", "address_stream_set"},
                {"site_passthrough_set", "address_passthrough_set"},
                {"site_dev_namespace_set", "address_dev_namespace_set"},
                {"site_revision_mark_set", "address_revision_mark_set"}, {"site_restore", "address_restore"},
                {"site_pause", "address_pause"}, {"site_ports_move", "address_ports_move"},
                {"site_files_move", "address_files_move"}, {"site_link_make", "address_link_make"},
                {"site_clone", "address_clone"}, {"host_set", "server_set"},
                {"host_admission_set", "server_admission_set"}, {"host_trust", "server_trust"},
                {"host_client_key_reset", "server_client_key_reset"},
                {"host_leftover_cleanup", "server_leftover_cleanup"}, {"host_media_set", "server_media_set"},
                {"dns_zone_set", "domain_set"}, {"dns_zone_import", "domain_import"},
                {"dns_zone_queries_read", "domain_queries_read"}, {"dns_zone_take_over", "domain_take_over"},
                {"settings_hosts_set", "settings_servers_set"}}) {
            rows.add(Arguments.of(TOOL, tool[0], tool[1]));
        }
        for (String[] kind : new String[][] {{"site", "address"}, {"host", "server"}, {"dns_zone", "domain"},
                {"host_account", "server_account"}}) {
            rows.add(Arguments.of(KIND, kind[0], kind[1]));
        }
        for (String[] argument : new String[][] {{"traffic_read", "site", "address"},
                {"dns_record_list", "dns_zone", "domain"}, {"app_docker_container_set", "host", "server"},
                {"app_create_from_template", "host", "server"}, {"database_set", "host", "server"},
                {"database_set", "database_engine", "database_server"}, {"stack_set", "host", "server"},
                {"app_move", "host", "server"}, {"backup_restore", "host", "server"},
                {"server_media_set", "host", "server"}, {"project_allowance_set", "hosts", "servers"},
                {"project_allowance_set", "max_sites", "max_addresses"}, {"quota_set", "max_sites", "max_addresses"},
                {"hostname_set", "site", "address"},
                {"protected_path_set", "site", "address"}, {"tv_link_set", "site", "address"},
                {"database_dump_restore", "site", "address"}, {"game_address_set", "address", "hostname"},
                {"certificate_order", "address", "hostname"}}) {
            rows.add(Arguments.of(argument[0], argument[1], argument[2]));
        }
        return rows.stream();
    }

    /** The session every row calls through, an administrator's preset key, opened once. */
    private static McpHttpSession admin;

    /** The session's key lives in the class run's database: a later run opens its own. */
    @AfterAll
    static void forgetSession() {
        admin = null;
    }

    /** The specified tools not built yet, each with what it waits for; the list only shrinks. */
    static final Map<String, String> NOT_BUILT = Map.of(
        "settings_spam_set", "the spam service ships no setting declarations to derive arguments from"
            + " (spamservice-needs.md)");

    @Test
    void everyToolIsSpecifiedAndEverySpecifiedToolIsBuiltOrSaysWhyNot() {
        McpHostServer server = Objects.requireNonNull(McpHostServers.get(HohenheimMcpModule.SERVER_NAME));
        assertThat(SPECIFIED).as("step 1: the specified names are sorted and named once").isSorted()
            .doesNotHaveDuplicates();
        assertThat(SPECIFIED).as("step 1: a tool not built is a specified one").containsAll(NOT_BUILT.keySet());
        Set<String> held = new TreeSet<>();
        for (McpHostTool tool : server.tools()) held.add(tool.name());
        Set<String> built = new TreeSet<>(SPECIFIED);
        built.removeAll(NOT_BUILT.keySet());
        Set<String> unspecified = new TreeSet<>(held);
        unspecified.removeAll(SPECIFIED);
        Set<String> missing = new TreeSet<>(built);
        missing.removeAll(held);
        System.out.println("MCP tools: " + SPECIFIED.size() + " specified, " + held.size() + " built, "
            + NOT_BUILT.size() + " not built: " + new TreeSet<>(NOT_BUILT.keySet()));
        assertThat(unspecified).as("step 2: tools the connection holds that no spec entry names").isEmpty();
        assertThat(missing).as("step 2: specified tools neither held nor named not built").isEmpty();
        assertThat(held).as("step 2: a tool named not built is not held").doesNotContainAnyElementsOf(
            NOT_BUILT.keySet());

        // 3. A renamed tool is held under its new name only, its former one answering for it; no former word or name
        //    of the loaded registries collides with a current one.
        assertThat(held).as("step 3: the former name is no tool of its own").doesNotContain("database_engine_set");
        assertThat(server.tool("database_server_set")).as("step 3: the new name").isNotNull();
        assertThat(McpToolSetContract.formerNameCollisions(server)).as("step 3: THE DRIFT").isEmpty();

        // 4. What a network lets in from the VPN and what its apps reach over it are two arguments of one tool, each
        //    named in the tool's words: neither direction is the panel's alone.
        McpHostTool networkSet = Objects.requireNonNull(server.tool("network_set"));
        Map<?, ?> taken = (Map<?, ?>) networkSet.inputSchema(TenantConduits.operator()).get("properties");
        assertThat(taken.keySet().stream().map(String::valueOf).toList()).as("step 4: both directions")
            .contains("reachable_over_vpn", "vpn_reaches");
        assertThat(networkSet.description(TenantConduits.operator())).as("step 4: said in its words")
            .contains("reachable_over_vpn", "vpn_reaches");

        // 5. The size of an app's shared memory is an argument of each tool whose kind runs a Docker container that can
        //    use it: never a static site's, which only serves files, nor a guest's with a system of its own. The most
        //    processes it may hold is one of the same tools and of the system container's, which has its own system.
        Map<String, List<String>> takenBy = Map.of(
            "shm_size_mb", List.of("app_application_set", "app_docker_container_set", "app_workspace_set"),
            "process_limit", List.of("app_application_set", "app_docker_container_set", "app_system_container_set",
                "app_workspace_set"),
            "backup_while_running", List.of("app_application_set", "app_docker_container_set", "app_workspace_set"));
        takenBy.forEach((limit, tools) -> assertThat(server.tools().stream().map(McpHostTool::name)
            .filter(name -> name.startsWith("app_"))
            .filter(name -> Objects.requireNonNull(server.tool(name)).inputSchema(TenantConduits.operator())
                .get("properties") instanceof Map<?, ?> arguments && arguments.containsKey(limit)))
            .as("step 5: who takes " + limit).containsExactlyInAnyOrderElementsOf(tools));

        // 6. An application's are set through its tool: the size refused above its memory in words, else both stored,
        //    the answer saying the app gets them at its next deploy, as its memory.
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "tool-shm");
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/app", "tag", "v1")));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        try {
            String code = McpCalls.code(InstanceModel.MODEL_ID, appId, TenantConduits.operator());
            McpHttpSession.Answer refused = admin().call("app_application_set", Map.of("code", code, "shm_size_mb",
                1024));
            assertThat(refused.error()).as("step 6: refused " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 6: naming both amounts").contains("shm_size_mb", "1024", "512");
            McpHttpSession.Answer set = admin().call("app_application_set", Map.of("code", code, "memory_limit_mb",
                2048, "shm_size_mb", 1024, "process_limit", 2048));
            assertThat(set.error()).as("step 6: set " + set.text()).isFalse();
            assertThat(set.text()).as("step 6: THE ASSERTION, when it arrives")
                .contains("shm_size_mb", "process_limit", "The app gets the change at its next deploy.");
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(appId)))
                .as("step 6: stored").containsEntry("shm_size_mb", 1024).containsEntry("memory_limit_mb", 2048)
                .containsEntry("process_limit", 2048);
            // Whether its backups copy it while it runs is read by the next backup: nothing of it waits for a deploy.
            McpHttpSession.Answer chosen = admin().call("app_application_set", Map.of("code", code,
                "backup_while_running", true));
            assertThat(chosen.text()).as("step 6: a backup's setting says when it counts")
                .contains("The next backup or snapshot follows it; nothing restarts.").doesNotContain("next deploy");
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(appId)))
                .as("step 6: and is stored").containsEntry("backup_while_running", true);
        } finally {
            HardDeletes.byId(Models.get(InstanceModel.class), appId);
        }
    }

    @ParameterizedTest(name = "[{index}] {0} {1} -> {2}")
    @MethodSource("renamed")
    void aRenamedNameAnswersByItsNewNameAndByItsOldOneSaidOnce(String on, String former, String current) {
        McpHttpSession session = admin();
        McpHttpSession.Answer now;
        McpHttpSession.Answer before;
        String said;
        if (TOOL.equals(on)) {
            now = session.call(current, Map.of());
            before = session.call(former, Map.of());
            said = "The tool " + former + " is now called " + current + ".";
        } else if (KIND.equals(on)) {
            now = session.call("list", Map.of("kind", current));
            before = session.call("list", Map.of("kind", former));
            said = "The kind " + former + " is now called " + current + ".";
            assertThat(now.error()).as("1: the kind lists by its word " + now.text()).isFalse();
        } else {
            now = session.call(on, Map.of(current, NAMES_NOTHING));
            before = session.call(on, Map.of(former, NAMES_NOTHING));
            said = "The argument " + former + " is now called " + current + ".";
            assertThat(now.text()).as("1: the argument is taken").doesNotContain("Unknown parameter");
        }
        // 1. The new name is the tool's, the kind's or the argument's own: nothing to say about it.
        assertThat(now.text()).as("1: the new name " + now.text()).doesNotContain("Unknown tool")
            .doesNotContain("is now called");
        // 2. THE ASSERTION: the old name still reaches it, and its answer says once, first, what it is called now.
        assertThat(before.text()).as("2: the old name " + before.text()).startsWith(said)
            .doesNotContain("Unknown tool").doesNotContain("Unknown parameter");
        assertThat(before.text().split("is now called", -1)).as("2: said once").hasSize(2);
    }

    @Test
    void aRetiredNameIsRefusedWithTheNameItHasNow() {
        // 1. "address" names a site now: the hostname tool's old name is refused with its new one, never run.
        McpHttpSession.Answer retired = admin().call("address_set", Map.of("site", NAMES_NOTHING, "hostname",
            "retired.example.test"));
        assertThat(retired.error()).as("step 1: refused " + retired.text()).isTrue();
        assertThat(retired.text()).as("step 1: THE ASSERTION, the pointer")
            .contains("The tool address_set is called hostname_set now; address names another kind.");
        assertThat(Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME
            .eq("retired.example.test")).count()).as("step 1: nothing was made").isZero();
        // 2. The kind it named is the site's now: list kind=address lists addresses, with nothing said.
        McpHttpSession.Answer listed = admin().call("list", Map.of("kind", "address"));
        assertThat(listed.error()).as("step 2: " + listed.text()).isFalse();
        assertThat(listed.text()).as("step 2: no alias said").doesNotContain("is now called");
        // 3. A released hostname keeps its old word, a word neither the site nor the hostname took.
        assertThat(AssistantNoun.of(ReleasedRouteClaimModel.MODEL_ID)).as("step 3").isEqualTo("released_hostname");
        assertThat(AssistantNoun.current("released_address")).as("step 3: its old word").isEqualTo(
            "released_hostname");
        assertThat(AssistantNoun.retiredBy("address")).as("step 3: who retired address")
            .isEqualTo(SiteDomainModel.MODEL_ID);
    }

    /** @return the administrator's session, opened on the first row */
    private McpHttpSession admin() {
        if (admin == null) {
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            admin = McpCalls.presetSession(server, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        }
        return admin;
    }
}
