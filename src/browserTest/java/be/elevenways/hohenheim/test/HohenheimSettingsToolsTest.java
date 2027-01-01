package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.cms.HohenheimSettingsSections;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.server.page.SettingsBackend;
import be.elevenways.zenit.cms.server.page.SettingsOperations;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingGroup;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.ApiSupport.user;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hohenheim's settings through the real MCP endpoint as an administrator's key: every section read, a plain, a
 * numeric, a secret and a host-only setting changed or refused by the argument it names, a stale revision refused, and
 * a person without the administrator right refused; and the drift: every setting a section shows is one argument.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimSettingsToolsTest extends HohenheimHttpTestBase {

    private static final Pattern REVISION = Pattern.compile("Revision: (\\S+)");

    /** The arguments every settings write takes beside its section's settings. */
    private static final List<String> REVIEW = List.of(SettingsOperations.REVISION, SettingsOperations.CONFIRMED,
        "request");

    @Test
    void anAdministratorReadsAndChangesTheSettingsByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters().toLowerCase();
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String dumpTarget = DatabaseBackups.configuredTargetName();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            // 1. Every section reads, each setting by the argument its tool takes; one only the host sets says so.
            for (HohenheimSettingsSections section : HohenheimSettingsSections.values()) {
                McpHttpSession.Answer read = admin.call("settings_read", Map.of("section", section.key()));
                assertThat(read.error()).as("step 1: " + section.key() + ": " + read.text()).isFalse();
                if (section.settingsDeclaredHere()) {
                    assertThat(read.text()).as("step 1: " + section.key() + " says its revision").contains("Revision:");
                }
            }
            String general = admin.call("settings_read", Map.of("section", "general")).text();
            assertThat(general).as("step 1: a stored name goes by its input name")
                .contains("unknown_hosts_message (").doesNotContain("not_found_message");
            assertThat(general).as("step 1: the port only the host sets").contains("http_port (")
                .contains("Only the host's operator can change this setting.");
            assertThat(general).as("step 1: an administrator's read says which build runs, never a public endpoint")
                .startsWith("Build: Hohenheim " + HostPreflight.controllerVersion());

            // 2. A plain setting: set, read back, reset to its default by null.
            String email = "ops-" + tag + "@example.test";
            McpHttpSession.Answer set = admin.call("settings_https_set", Map.of("lets_encrypt_email", email));
            assertThat(set.error()).as("step 2: " + set.text()).isFalse();
            assertThat(set.text()).as("step 2: what changed").contains("lets_encrypt_email").contains("Revision:");
            assertThat(admin.call("settings_read", Map.of("section", "https")).text()).as("step 2: read back")
                .contains(email);
            McpHttpSession.Answer reset = admin.call("settings_https_set", nulls("lets_encrypt_email"));
            assertThat(reset.error()).as("step 2: " + reset.text()).isFalse();
            assertThat(admin.call("settings_read", Map.of("section", "https")).text()).as("step 2: reset")
                .doesNotContain(email);

            // 3. A number with a limit: below it refused by its name, then the two capacity settings set and read.
            McpHttpSession.Answer low = admin.call("settings_apps_set", Map.of("reclaim_min_age_hours", 0));
            assertThat(low.error()).as("step 3: below its minimum: " + low.text()).isTrue();
            assertThat(low.text()).as("step 3: the refusal names it").contains("reclaim_min_age_hours");
            McpHttpSession.Answer capacity = admin.call("settings_servers_set", Map.of("host_memory_reserve_mb", 1536,
                "memory_overcommit_ratio", 1.5));
            assertThat(capacity.error()).as("step 3: " + capacity.text()).isFalse();
            assertThat(admin.call("settings_read", Map.of("section", "hosts")).text()).as("step 3: read back")
                .contains("host_memory_reserve_mb (").contains("1536").contains("1.5");

            // 4. A secret goes in and never comes out: read only as set.
            String key = "proteus-key-" + tag;
            McpHttpSession.Answer secret = admin.call("settings_signin_set", Map.of("access_key", key));
            assertThat(secret.error()).as("step 4: " + secret.text()).isFalse();
            assertThat(secret.text()).as("step 4: the secret is not answered").doesNotContain(key);
            String signin = admin.call("settings_read", Map.of("section", "signin")).text();
            assertThat(signin).as("step 4: read as set, never shown").doesNotContain(key);
            assertThat(line(signin, "access_key")).as("step 4: read as set").contains(": set");

            // 5. A setting only the host sets is refused by its name, saying why.
            McpHttpSession.Answer port = admin.call("settings_general_set", Map.of("http_port", 8081));
            assertThat(port.error()).as("step 5: " + port.text()).isTrue();
            assertThat(port.text()).as("step 5: names it and why").contains("http_port")
                .contains("Only the host's operator can change this setting.");
            // 5b. One kept to people reads, says so, and is refused by its name: the SSH trap and the passwords tried there.
            String blocking = admin.call("settings_read", Map.of("section", "blocking")).text();
            for (String name : List.of("ssh_trap_enabled", "ssh_trap_keep_passwords")) {
                assertThat(line(blocking, name)).as("step 5b: read").contains("Only a person changes this setting");
                McpHttpSession.Answer kept = admin.call("settings_blocking_set", Map.of(name, true));
                assertThat(kept.error()).as("step 5b: " + kept.text()).isTrue();
                assertThat(kept.text()).as("step 5b: names it and why").contains(name)
                    .contains("Only a person changes this setting");
            }
            assertThat(HohenheimSettings.isOn(HohenheimSettings.SshTrap.ENABLED)).as("step 5b: unchanged").isFalse();


            // 6. A revision read before another change is refused, naming the revision.
            String before = revisionIn(admin.call("settings_read", Map.of("section", "https")).text());
            assertThat(admin.call("settings_https_set", Map.of("lets_encrypt_email", email)).error())
                .as("step 6: a change moves the revision").isFalse();
            McpHttpSession.Answer stale = admin.call("settings_https_set", Map.of("lets_encrypt_email",
                "late-" + email, SettingsOperations.REVISION, before));
            assertThat(stale.error()).as("step 6: stale: " + stale.text()).isTrue();
            assertThat(stale.text()).as("step 6: the refusal names the revision").contains("revision");

            // 7. A person without the administrator right reads and changes nothing.
            McpHttpSession person = McpCalls.presetSession(server, endpoint,
                user("mcp-settings-" + tag + "@surface.test", "Mcp Settings"), "Mcp Settings");
            assertThat(person.call("settings_read", Map.of("section", "general")).error())
                .as("step 7: no read for a non-administrator").isTrue();
            assertThat(person.call("settings_https_set", Map.of("lets_encrypt_email", email)).error())
                .as("step 7: no change for a non-administrator").isTrue();

            // 8. The storage every database's dumps go to is the administrator's to set, by its code as every tool
            //    names a record, or by its name, which is what is stored; a name no storage carries is refused naming
            //    the storages offered; a dump refused for want of one names this tool to a tool's caller, never the
            //    panel's "Settings, under Database".
            Path folder = Files.createTempDirectory("hh-settings-dumps");
            cleanUp.push(() -> folder.toFile().delete());
            String storage = "mcp-settings-dumps-" + tag;
            int storageId = FixtureRows.record(BackupTargetModel.class, cleanUp, row -> {
                row.set(BackupTargetModel.NAME, storage);
                row.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                row.set(BackupTargetModel.SETTINGS, Map.of("path", folder.toString()));
            });
            String storageCode = McpCalls.code(BackupTargetModel.MODEL_ID, storageId,
                TenantConduits.operator());
            McpHttpSession.Answer byCode = admin.call("settings_backups_set", Map.of("backup_target", storageCode));
            assertThat(byCode.error()).as("step 8: by its code (R3: BT105 refused): " + byCode.text()).isFalse();
            assertThat(DatabaseBackups.configuredTargetName()).as("step 8: THE ASSERTION, the dumps go there")
                .isEqualTo(storage);
            McpHttpSession.Answer dumpsTo = admin.call("settings_backups_set", Map.of("backup_target", storage));
            assertThat(dumpsTo.error()).as("step 8: by its name: " + dumpsTo.text()).isFalse();
            assertThat(line(admin.call("settings_read", Map.of("section", "backups")).text(), "backup_target"))
                .as("step 8: read back").contains(storage);
            McpHttpSession.Answer nowhere = admin.call("settings_backups_set", Map.of("backup_target",
                "nowhere-" + tag));
            assertThat(nowhere.error()).as("step 8: no storage of that name: " + nowhere.text()).isTrue();
            assertThat(nowhere.text()).as("step 8: the refusal names it and the storages offered")
                .contains("backup_target").contains("must be one of: ").contains(storage);
            assertThat(TenantConduits.operator().text(McpToolSurface.forTool(
                    HohenheimMicrocopy.DATABASE.of("back_up_no_target"))))
                .as("step 8: the refusal's tool words").contains("settings_backups_set backup_target")
                .doesNotContain("Settings, under Database");

            // 9. (RA1) Where this Hohenheim's own recovery archive goes is the administrator's to set by tool, never a
            //    file on the server only the host's operator edits; it holds from the next archive on, no restart,
            //    and its read says where that storage lies against the database it holds, as an app's storage says
            //    it of the app's data. The archive made then lies on it.
            String recoveryBefore = ControlPlaneBackups.configuredDestinationName();
            String backupPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_PATH);
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH, backupPath));
            cleanUp.push(() -> admin.call("settings_backups_set", recoveryBefore == null
                ? nulls("control_plane_backup_target") : Map.of("control_plane_backup_target", recoveryBefore)));
            McpHttpSession.Answer place = admin.call("settings_backups_set",
                Map.of("control_plane_backup_target", storageCode));
            assertThat(place.error()).as("step 9: THE ASSERTION, set by tool: " + place.text()).isFalse();
            assertThat(place.text()).as("step 9: no restart asked").doesNotContain("restart");
            assertThat(ControlPlaneBackups.configuredDestinationName()).as("step 9: in effect at once")
                .isEqualTo(storage);
            assertThat(line(admin.call("settings_read", Map.of("section", "backups")).text(),
                    "control_plane_backup_target"))
                .as("step 9: the read names it and where it lies, never the host's file")
                .contains(storage).contains("The recovery archive goes to " + storage)
                .doesNotContain("Only the host's operator");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_PATH,
                Files.createTempDirectory("hh-settings-recovery").toString());
            ControlPlaneBackups.Archive made = ControlPlaneBackups.backupNow();
            assertThat(folder.resolve(made.key())).as("step 9: the next archive lies on that storage").exists();
            cleanUp.push(() -> folder.resolve(made.key()).toFile().delete());

            // 10. (FO144 6) A Borg repository whose passphrase nobody was shown takes no recovery archive: a tool
            //     naming it is refused in the words the archive itself is refused in; one the archive already goes to
            //     stays while the section's other settings are written; once shown, it is taken.
            String borg = "mcp-settings-borg-" + tag;
            int borgId = FixtureRows.record(BackupTargetModel.class, cleanUp, row -> {
                row.set(BackupTargetModel.NAME, borg);
                row.set(BackupTargetModel.KIND, BorgStorageKind.ID.toString());
                row.set(BackupTargetModel.SETTINGS, Map.of());
                row.set(BackupTargetModel.REPOSITORY, Map.of(BorgRepository.ID, "repository-" + tag));
            });
            String borgCode = McpCalls.code(BackupTargetModel.MODEL_ID, borgId, TenantConduits.operator());
            // Popped before the storage goes: a storage the recovery archive still names is never removed.
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
                recoveryBefore));
            McpHttpSession.Answer neverShown = admin.call("settings_backups_set",
                Map.of("control_plane_backup_target", borgCode));
            assertThat(neverShown.error()).as("step 10: refused while never shown: " + neverShown.text()).isTrue();
            assertThat(neverShown.text()).as("step 10: in the archive's own refusal")
                .contains("Not for the recovery archive yet");
            assertThat(ControlPlaneBackups.configuredDestinationName()).as("step 10: nothing written")
                .isEqualTo(storage);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, borg);
            McpHttpSession.Answer beside = admin.call("settings_backups_set", Map.of("backup_target", storage));
            assertThat(beside.error()).as("step 10: the stored one is not newly refused: " + beside.text()).isFalse();
            assertThat(ControlPlaneBackups.configuredDestinationName()).as("step 10: and stays").isEqualTo(borg);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, storage);
            Row shown = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(borgId));
            shown.set(BackupTargetModel.REPOSITORY, Map.of(BorgRepository.ID, "repository-" + tag,
                BorgRepository.SHOWN_AT, Now.instant().toString()));
            Models.get(BackupTargetModel.class).save(shown);
            McpHttpSession.Answer taken = admin.call("settings_backups_set",
                Map.of("control_plane_backup_target", borgCode));
            assertThat(taken.error()).as("step 10: taken once shown: " + taken.text()).isFalse();
            assertThat(ControlPlaneBackups.configuredDestinationName()).as("step 10: it goes there").isEqualTo(borg);
        } finally {
            admin.call("settings_https_set", nulls("lets_encrypt_email"));
            admin.call("settings_servers_set", nulls("host_memory_reserve_mb", "memory_overcommit_ratio"));
            admin.call("settings_signin_set", nulls("access_key"));
            admin.call("settings_backups_set", dumpTarget == null ? nulls("backup_target")
                : Map.of("backup_target", dumpTarget));
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }

    /**
     * Drift: every setting a section of the settings page shows is reached by exactly one argument of its tool, and one
     * only the host or only a person sets by none; the spam service's section, whose settings it declares itself, has none.
     */
    @Test
    void everySettingASectionShowsIsOneArgumentOfItsTool() {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        Map<String, TreeSet<String>> schemas = new LinkedHashMap<>();
        for (Map<String, Object> tool : admin.tools()) {
            TreeSet<String> names = new TreeSet<>();
            ((Map<?, ?>) ((Map<?, ?>) tool.get("inputSchema")).get("properties")).keySet()
                .forEach(name -> names.add(String.valueOf(name)));
            schemas.put(String.valueOf(tool.get("name")), names);
        }
        int arguments = 0;
        for (HohenheimSettingsSections section : HohenheimSettingsSections.values()) {
            String tool = "settings_" + section.toolWord() + "_set";
            if (!section.settingsDeclaredHere()) {
                assertThat(schemas).as("step 1: " + section.key() + " has no write here").doesNotContainKey(tool);
                continue;
            }
            SettingsPage.Mount mount = Objects.requireNonNull(section.mount(), section.key());
            SettingsBackend.Snapshot snapshot = mount.backend().snapshot();
            Map<String, SettingDefinition<?>> declared = new HashMap<>();
            collect(snapshot.rootGroup(), snapshot.rootGroup(), declared);
            List<String> taken = new ArrayList<>();
            List<String> kept = new ArrayList<>();
            snapshot.settings().forEach((path, state) -> {
                SettingDefinition<?> setting = Objects.requireNonNull(declared.get(path), path);
                (state.writeRefusal() == SettingsBackend.RefusalKind.HOST_ONLY || setting.notForAssistants() != null
                    ? kept : taken).add(setting.getInputName());
            });
            TreeSet<String> offered = new TreeSet<>(Objects.requireNonNull(schemas.get(tool), tool));
            assertThat(offered).as("step 2: " + tool + " takes its revision").contains(SettingsOperations.REVISION);
            offered.removeAll(REVIEW);
            assertThat(offered).as("step 2: " + tool + " takes each setting its section shows, once")
                .containsExactlyInAnyOrderElementsOf(taken);
            assertThat(offered).as("step 2: " + tool + " takes no setting only the host or a person sets")
                .noneMatch(kept::contains);
            arguments += taken.size();
        }
        assertThat(arguments).as("step 3: the sections' settings were read").isGreaterThan(80);
        assertThat(schemas.get("settings_servers_set")).as("step 3: the capacity settings are arguments")
            .contains("host_memory_reserve_mb", "memory_overcommit_ratio");
    }

    private static void collect(SettingGroup root, SettingGroup group, Map<String, SettingDefinition<?>> out) {
        for (SettingDefinition<?> definition : group.getSettingDefinitions().values()) {
            out.put(definition.getPathFrom(root), definition);
        }
        for (SettingGroup child : group.getChildGroups().values()) collect(root, child, out);
    }

    /** @return the arguments, each null: a reset to the settings' defaults */
    private static Map<String, Object> nulls(String... names) {
        Map<String, Object> arguments = new HashMap<>();
        for (String name : names) arguments.put(name, null);
        return arguments;
    }

    /** @return the line of a reading that names the argument */
    private static String line(String reading, String argument) {
        return reading.lines().filter(line -> line.startsWith(argument + " (")).findFirst()
            .orElseThrow(() -> new AssertionError(argument + " is not read in: " + reading));
    }

    private static String revisionIn(String reading) {
        Matcher matcher = REVISION.matcher(reading);
        assertThat(matcher.find()).as("a reading says its revision: " + reading).isTrue();
        return matcher.group(1);
    }
}
