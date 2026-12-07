package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.KerberosKdc;
import be.elevenways.hohenheim.server.instance.KerberosKdcTemplateSeeder;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The Kerberos KDC starter on a server that answers nothing: the template as it is seeded (the built-in image it
 * names, its Kerberos ports published to the local network alone, its realm question, generated master password,
 * config files and data folder), an app made from it, the app_kerberos acts refused in words before anything
 * changes, the template and app brought back onto what the code owns of them at every boot, and a keytab it keeps
 * taken by its name for a server's Kerberos and a folder of it.
 *
 * AIDEV-NOTE: nothing runs here; the load, the keytab and a kinit through the app are KerberosKdcLiveTest's proof on
 * Daystrom.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class KerberosKdcJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "kdc-journey-";

    @Test
    void aKdcAppIsMadeFromItsStarterAndItsActsAreRefusedInWordsBeforeAnythingChanges() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        UUID person = null;
        int serverId = server(PREFIX + tag);
        // Its apps' data folders are made on a hermetic storage, never the server's.
        FakeHostVolumes.install();
        try {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. The starter is seeded as a container app on the built-in kerberos-kdc image, tagged by a hash of its
            //    packaged context, which every server builds: the Kerberos, kpasswd and kadmin ports on their own
            //    numbers, to the server's local network alone; the KILL capability its launcher signals the daemons'
            //    user with and a minute to dump at a stop; the realm a required question, the master password
            //    generated and delivered as a file; kdc.conf, kadm5.acl and krb5.conf reading the realm; the database in
            //    a folder only the app writes, and a load folder beside it.
            Row template = Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(StarterTemplate.KERBEROS_KDC.familyName()))
                .where(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER)).first();
            assertThat(template).as("step 1: the starter is seeded").isNotNull();
            assertThat(template.get(InstanceTemplateModel.APPROVED_AT)).as("step 1: offered to administrators alone")
                .isNull();
            Map<String, Object> settings = RawValues.map(template.get(InstanceTemplateModel.SETTINGS));
            String tagged = KerberosKdc.reference();
            assertThat(tagged).as("step 1: tagged by its content").matches("hohenheim/kerberos-kdc:[0-9a-f]{16}");
            assertThat(settings).as("step 1: the image").containsEntry("image", "hohenheim/kerberos-kdc")
                .containsEntry("tag", tagged.substring(tagged.indexOf(':') + 1))
                .containsEntry("capabilities", List.of("KILL"));
            assertThat(((Number) settings.get("stop_grace_seconds")).intValue()).as("step 1: a minute to dump")
                .isEqualTo(60);
            assertThat(((Number) settings.get("memory_limit_mb")).intValue()).as("step 1: its memory").isEqualTo(128);
            assertThat(settings.get("published_ports")).as("step 1: the ports, to the local network alone")
                .isEqualTo(Map.of("kerberos", "88:88/tcp from local", "kerberos_udp", "88:88/udp from local",
                    "kpasswd", "464:464/tcp from local", "kpasswd_udp", "464:464/udp from local",
                    "kadmin", "749:749/tcp from local"));
            Row image = RuntimeImages.builtinFor(tagged);
            assertThat(image).as("step 1: the image is a built-in").isNotNull();
            assertThat((String) image.get(RuntimeImageModel.BUILD_CONTEXT)).isEqualTo("images/kerberos-kdc");
            int templateId = template.get(InstanceTemplateModel.ID);
            Map<String, String> questions = new LinkedHashMap<>();
            for (Row variable : Models.get(InstanceTemplateVariableModel.class).find()
                    .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId)).all()) {
                questions.put(variable.get(InstanceTemplateVariableModel.KEY),
                    variable.get(InstanceTemplateVariableModel.TYPE) + " "
                        + variable.get(InstanceTemplateVariableModel.REQUIRED) + " "
                        + RawValues.map(variable.get(InstanceTemplateVariableModel.SETTINGS)).get("delivery"));
            }
            assertThat(questions).as("step 1: the realm asked, the master password generated as a file")
                .isEqualTo(Map.of("KDC_REALM", "hohenheim:string true null",
                    "KDC_MASTER_PASSWORD", "hohenheim:secret false file"));
            Map<String, String> files = new LinkedHashMap<>();
            for (Row file : Models.get(InstanceTemplateFileModel.class).findByTemplateId(templateId)) {
                files.put(file.get(InstanceTemplateFileModel.CONTAINER_PATH),
                    file.get(InstanceTemplateFileModel.CONTENT));
            }
            assertThat(files.keySet()).as("step 1: its config files")
                .containsExactlyInAnyOrder("/etc/krb5kdc/kdc.conf", "/etc/krb5kdc/kadm5.acl", "/etc/krb5.conf");
            assertThat(files.get("/etc/krb5kdc/kdc.conf")).as("step 1: the database in the data folder, the key"
                    + " outside it").contains("{{KDC_REALM}} = {")
                .contains("database_name = /var/lib/krb5kdc/principal")
                .contains("key_stash_file = /etc/krb5kdc/stash");
            assertThat(files.get("/etc/krb5kdc/kadm5.acl")).isEqualTo("*/admin@{{KDC_REALM}} *\n");
            Map<String, Object> folders = new LinkedHashMap<>();
            for (Row volume : Models.get(InstanceTemplateVolumeModel.class).find()
                    .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId)).all()) {
                folders.put(volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH),
                    Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.MANAGED)));
            }
            assertThat(folders).as("step 1: the database folder the app alone writes, and the load folder")
                .isEqualTo(Map.of("/var/lib/krb5kdc", true, "/var/lib/krb5kdc-load", false));

            // 2. An app made from it: a realm in small letters is refused by the question, a good one is answered
            //    in its files, and its master password is minted as a secret staged as a file, never in the app's
            //    environment; its database folder stays the app's alone. Its ports opened beyond the local network are
            //    said in the settings tool's answer, never refused.
            Violations lower = catchThrowableOfType(Violations.class, () -> new InstanceTemplates()
                .createFromTemplate(template, PREFIX + "lower-" + tag, serverId,
                    Map.of("KDC_REALM", "example.test"), operator));
            assertThat((Object) lower).as("step 2: a realm in small letters is refused").isNotNull();
            int kdc = new InstanceTemplates().createFromTemplate(template, PREFIX + tag, serverId,
                Map.of("KDC_REALM", "EXAMPLE.TEST"), operator);
            InstanceVariables variables = new InstanceVariables();
            Row made = Models.get(InstanceModel.class).findById(kdc);
            assertThat(variables.startEnvironment(made)).as("step 2: the environment holds the realm, no key")
                .containsEntry("KDC_REALM", "EXAMPLE.TEST").doesNotContainKey("KDC_MASTER_PASSWORD");
            assertThat(variables.filesFor(kdc).keySet()).as("step 2: the master password is a file")
                .containsExactly("KDC_MASTER_PASSWORD");
            assertThat(variables.filesFor(kdc).get("KDC_MASTER_PASSWORD")).as("step 2: minted")
                .hasSizeGreaterThanOrEqualTo(32);
            assertThat(Models.get(InstanceFileModel.class).findByInstanceId(kdc)).as("step 2: its three files")
                .hasSize(3);
            Map<String, Object> appFolders = new LinkedHashMap<>();
            for (Row volume : Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(kdc)).all()) {
                appFolders.put(volume.get(InstanceVolumeModel.CONTAINER_PATH),
                    Boolean.TRUE.equals(volume.get(InstanceVolumeModel.MANAGED)));
            }
            assertThat(appFolders).as("step 2: its folders, the database one the app's alone")
                .isEqualTo(Map.of("/var/lib/krb5kdc", true, "/var/lib/krb5kdc-load", false));
            assertThat(KerberosKdc.isKdc(made)).isTrue();
            String kdcCode = McpCalls.code(InstanceModel.MODEL_ID, kdc, operator);
            assertThat(admin.call("app_docker_container_set", Map.of("code", kdcCode, "memory_limit_mb", 160)).text())
                .as("step 2: a change that leaves the ports to the local network warns of nothing")
                .doesNotContain("beyond the local network");
            List<Map<String, Object>> ports = new ArrayList<>();
            for (Object[] port : new Object[][] {{"kerberos", 88, "tcp"}, {"kerberos_udp", 88, "udp"},
                    {"kpasswd", 464, "tcp"}, {"kpasswd_udp", 464, "udp"}, {"kadmin", 749, "tcp"}}) {
                ports.add(Map.of("name", port[0], "container_port", port[1], "host_port", port[1],
                    "protocol", port[2], "from", "kadmin".equals(port[0]) ? "local,203.0.113.0/24" : "local"));
            }
            McpHttpSession.Answer widened = admin.call("app_docker_container_set", Map.of("code", kdcCode,
                "published_ports", ports));
            assertThat(widened.error()).as("step 2: widened, never refused: " + widened.text()).isFalse();
            assertThat(widened.text()).as("step 2: and said in words naming the port")
                .contains("ports kadmin are open beyond the local network");

            // 3. Refused in words before anything changes: an app that runs no KDC, a dump or a stash outside the
            //    load folder, a principal that is no name, a secret key that is the KDC's own, and a load and a keytab
            //    while its server cannot be reached (the live journey runs both on a real one).
            int plain = plainApp(PREFIX + "plain-" + tag, serverId);
            assertThat(admin.call("app_kerberos", Map.of("code", McpCalls.code(InstanceModel.MODEL_ID, plain,
                    operator), "act", "keytab", "principal", "nfs/nas.example.test")).error())
                .as("step 3: an app that runs no KDC").isTrue();
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "load",
                "dump", "/etc/shadow")), "step 3: outside the load folder", "/var/lib/krb5kdc-load");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "load",
                "dump", "/var/lib/krb5kdc-load/../../etc/shadow")), "step 3: out of it by ..",
                "/var/lib/krb5kdc-load");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "load",
                "dump", "/var/lib/krb5kdc-load/realm.dump", "stash", "/var/lib/krb5kdc/stash")),
                "step 3: a stash outside the load folder", "/var/lib/krb5kdc-load");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "keytab",
                "principal", "nfs/nas'; rm -rf /")), "step 3: no principal", "That is no principal");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "keytab",
                "principal", "nfs/nas.example.test", "secret", "KDC_STASH")), "step 3: the KDC's own secret",
                "is none of the KDC's own");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "load",
                "dump", "/var/lib/krb5kdc-load/realm.dump")), "step 3: a load while its server is unreached",
                "cannot be addressed");
            assertRefused(admin.call("app_kerberos", Map.of("code", kdcCode, "act", "keytab",
                "principal", "nfs/nas.example.test")), "step 3: a keytab while its server is unreached",
                "cannot be addressed");

            // 4. A person who manages the app but is no administrator is refused both acts.
            person = ApiSupport.user(PREFIX + tag + "@hohenheim.local", "KDC person");
            RecordGrants.grant(GrantSubjectType.USER, person, InstanceModel.MODEL_ID, kdc,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession his = McpCalls.presetSession(server, endpoint, person, "KDC person");
            assertThat(his.call("app_kerberos", Map.of("code", kdcCode, "act", "keytab",
                "principal", "nfs/nas.example.test")).error()).as("step 4: no administrator").isTrue();
            List<String> kept = new ArrayList<>();
            for (Row variable : Models.get(InstanceVariableModel.class).findByInstanceId(kdc)) {
                kept.add(variable.get(InstanceVariableModel.KEY));
            }
            assertThat(kept).as("step 4: nothing was kept").containsExactlyInAnyOrder("KDC_REALM",
                "KDC_MASTER_PASSWORD");

            // 5. What the code owns follows it at every boot, an operator's values never: the template and the app left
            //    as an older build made them (an older image, a capability of the operator's alone, a short stop, the
            //    master password and a stash in the app's environment, its database folder anyone's to write, no load
            //    folder) take the code's again; the app keeps its memory, its widened ports, its realm, its keys'
            //    values and the operator's capability beside KILL, and the template its ports.
            String current = tagged.substring(tagged.indexOf(':') + 1);
            Map<String, Object> appBefore = InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(kdc));
            Map<String, Object> olderApp = new LinkedHashMap<>(appBefore);
            olderApp.put("tag", "older");
            olderApp.put("capabilities", List.of("NET_BIND_SERVICE"));
            olderApp.put("stop_grace_seconds", 10);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(kdc))
                .assign(InstanceModel.SETTINGS, olderApp).bypassBehaviours().updateAll();
            Map<String, Object> olderTemplate = new LinkedHashMap<>(settings);
            olderTemplate.put("tag", "older");
            olderTemplate.remove("capabilities");
            olderTemplate.put("stop_grace_seconds", 10);
            Models.get(InstanceTemplateModel.class).find().where(InstanceTemplateModel.ID.eq(templateId))
                .assign(InstanceTemplateModel.SETTINGS, olderTemplate).bypassBehaviours().updateAll();
            for (Row question : Models.get(InstanceTemplateVariableModel.class).find()
                    .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId)).all()) {
                Map<String, Object> asked = new LinkedHashMap<>(RawValues.map(
                    question.get(InstanceTemplateVariableModel.SETTINGS)));
                asked.remove("delivery");
                Models.get(InstanceTemplateVariableModel.class).find()
                    .where(InstanceTemplateVariableModel.ID.eq(question.get(InstanceTemplateVariableModel.ID)))
                    .assign(InstanceTemplateVariableModel.SETTINGS, asked).bypassBehaviours().updateAll();
            }
            String password = variables.filesFor(kdc).get("KDC_MASTER_PASSWORD");
            variables.setValue(kdc, null, "KDC_STASH", "secret", "c3Rhc2ggb2YgYW4gb2xkZXIgYnVpbGQ=");
            Models.get(InstanceVariableModel.class).find().where(InstanceVariableModel.INSTANCE_ID.eq(kdc))
                .assign(InstanceVariableModel.DELIVERY, (Object) null).bypassBehaviours().updateAll();
            Models.get(InstanceTemplateVolumeModel.class).find()
                .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId))
                .assign(InstanceTemplateVolumeModel.MANAGED, false).bypassBehaviours().updateAll();
            HardDeletes.where(Models.get(InstanceTemplateVolumeModel.class), Criteria.and(
                InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId),
                InstanceTemplateVolumeModel.NAME.eq(KerberosKdc.LOAD_VOLUME)));
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(kdc))
                .assign(InstanceVolumeModel.MANAGED, false).bypassBehaviours().updateAll();
            HardDeletes.where(Models.get(InstanceVolumeModel.class), Criteria.and(
                InstanceVolumeModel.INSTANCE_ID.eq(kdc), InstanceVolumeModel.NAME.eq(KerberosKdc.LOAD_VOLUME)));
            assertThat(variables.startEnvironment(Models.get(InstanceModel.class).findById(kdc)))
                .as("step 5: drifted, the keys in its environment").containsKeys("KDC_MASTER_PASSWORD", "KDC_STASH");
            KerberosKdcTemplateSeeder.follow();
            Map<String, Object> followed = RawValues.map(Models.get(InstanceTemplateModel.class).findById(templateId)
                .get(InstanceTemplateModel.SETTINGS));
            Map<String, Object> asked = new LinkedHashMap<>();
            for (Row question : Models.get(InstanceTemplateVariableModel.class).find()
                    .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId)).all()) {
                asked.put(question.get(InstanceTemplateVariableModel.KEY),
                    RawValues.map(question.get(InstanceTemplateVariableModel.SETTINGS)).get("delivery"));
            }
            Map<String, Object> templateFolders = new LinkedHashMap<>();
            for (Row volume : Models.get(InstanceTemplateVolumeModel.class).find()
                    .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId)).all()) {
                templateFolders.put(volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH),
                    Boolean.TRUE.equals(volume.get(InstanceTemplateVolumeModel.MANAGED)));
            }
            assertThat(List.of(followed.get("tag"), followed.get("capabilities"),
                    ((Number) followed.get("stop_grace_seconds")).intValue(), followed.get("published_ports"),
                    String.valueOf(asked.get("KDC_MASTER_PASSWORD")), String.valueOf(asked.get("KDC_REALM")),
                    templateFolders))
                .as("step 5: THE ASSERTION, the template follows the code and keeps its ports")
                .containsExactly(current, List.of("KILL"), 60, settings.get("published_ports"), "file", "null",
                    Map.of("/var/lib/krb5kdc", true, "/var/lib/krb5kdc-load", false));
            Row followedApp = Models.get(InstanceModel.class).findById(kdc);
            Map<String, Object> appSettings = InstanceModel.settingsOf(followedApp);
            Map<String, Object> appFoldersNow = new LinkedHashMap<>();
            for (Row volume : Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.eq(kdc)).all()) {
                appFoldersNow.put(volume.get(InstanceVolumeModel.CONTAINER_PATH),
                    Boolean.TRUE.equals(volume.get(InstanceVolumeModel.MANAGED)));
            }
            assertThat(List.of(appSettings.get("tag"), appSettings.get("capabilities"),
                    ((Number) appSettings.get("stop_grace_seconds")).intValue(),
                    ((Number) appSettings.get("memory_limit_mb")).intValue(), appSettings.get("published_ports"),
                    appFoldersNow))
                .as("step 5: THE ASSERTION, the app follows the code and keeps its memory and widened ports")
                .containsExactly(current, List.of("KILL", "NET_BIND_SERVICE"), 60, 160,
                    appBefore.get("published_ports"), Map.of("/var/lib/krb5kdc", true, "/var/lib/krb5kdc-load", false));
            assertThat(variables.startEnvironment(followedApp)).as("step 5: its environment holds the realm, no key")
                .containsEntry("KDC_REALM", "EXAMPLE.TEST").doesNotContainKeys("KDC_MASTER_PASSWORD", "KDC_STASH");
            assertThat(variables.filesFor(kdc)).as("step 5: the keys are files again, their values unchanged")
                .isEqualTo(Map.of("KDC_MASTER_PASSWORD", password, "KDC_STASH", "c3Rhc2ggb2YgYW4gb2xkZXIgYnVpbGQ="));

            // 6. A keytab the app keeps is taken by naming it, never carried by hand: a server's Kerberos and a Kerberos
            //    folder of it name the app's code and the secret; the bytes reach the server's helper and no answer.
            //    Refused in words before anything reaches the server: no such shape, a keytab given beside it, a code
            //    naming no app, an app that runs no KDC, a secret it does not keep; a person who manages the app but
            //    may not administer the server is refused by the server's own gate.
            FakeRemoteMounts.install();
            String hostKeytab = "aG9zdC1rZXl0YWItZnJvbS1rZGM=";
            String archiveKeytab = "YXJjaGl2ZS1rZXl0YWItZnJvbS1rZGM=";
            variables.setSecret(kdc, "KEYTAB_HOST", hostKeytab, VariableDelivery.KEPT);
            variables.setSecret(kdc, "KEYTAB_ARCHIVE", archiveKeytab, VariableDelivery.KEPT);
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            String plainCode = McpCalls.code(InstanceModel.MODEL_ID, plain, operator);
            Map<String, Object> realm = Map.of("code", serverCode, "realm", "EXAMPLE.TEST", "domain", "example.test",
                "kdcs", "kdc.example.test");
            for (List<String> refused : List.of(List.of("KEYTAB_HOST", "Name where the keytab is kept"),
                    List.of(kdcCode + ":keytab host", "Name where the keytab is kept"),
                    List.of("AP999999:KEYTAB_HOST", "No app you can read has the code AP999999"),
                    List.of(plainCode + ":KEYTAB_HOST", "runs no Kerberos KDC"),
                    List.of(kdcCode + ":KEYTAB_NONE", "keeps no keytab under KEYTAB_NONE"),
                    // The realm's own secrets are held by the app too, delivered as files: never a keytab to take.
                    List.of(kdcCode + ":KDC_MASTER_PASSWORD", "keeps no keytab under KDC_MASTER_PASSWORD"),
                    List.of(kdcCode + ":KDC_STASH", "keeps no keytab under KDC_STASH"))) {
                Map<String, Object> named = new LinkedHashMap<>(realm);
                named.put("keytab_from", refused.get(0));
                assertRefused(admin.call("server_kerberos_set", named), "step 6: " + refused.get(0), refused.get(1));
            }
            Map<String, Object> both = new LinkedHashMap<>(realm);
            both.putAll(Map.of("keytab_from", kdcCode + ":KEYTAB_HOST", "keytab", "b3RoZXI="));
            assertRefused(admin.call("server_kerberos_set", both), "step 6: both given", "not both");
            Map<String, Object> fromKdc = new LinkedHashMap<>(realm);
            fromKdc.put("keytab_from", kdcCode + ":KEYTAB_HOST");
            assertThat(his.call("server_kerberos_set", fromKdc).error()).as("step 6: no administrator of the server")
                .isTrue();
            assertThat(FakeRemoteMounts.SEEN).as("step 6: nothing reached the server").isEmpty();
            McpHttpSession.Answer set = admin.call("server_kerberos_set", fromKdc);
            assertThat(set.error()).as("step 6: " + set.text()).isFalse();
            assertThat(set.text()).as("step 6: said, the keytab in no answer").contains("signs in to EXAMPLE.TEST")
                .doesNotContain(hostKeytab);
            assertThat(FakeRemoteMounts.SERVER_KEYTABS).as("step 6: THE ASSERTION, the app's keytab reached the helper")
                .containsEntry(PREFIX + tag, hostKeytab);
            String serverRead = admin.call("read", Map.of("codes", List.of(serverCode))).text();
            assertThat(serverRead).as("step 6: the server's read says its Kerberos, never its keytab\n" + serverRead)
                .contains("EXAMPLE.TEST").contains("example.test").contains("kdc.example.test")
                .contains("A host keytab is held").doesNotContain(hostKeytab);
            McpHttpSession.Answer folder = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                "archive-" + tag, "remote_kind", "nfs", "remote_address", "nas.example.test", "remote_path",
                "/volume1/archive", "remote_options", "sec=krb5p", "remote_principal", "archive@EXAMPLE.TEST",
                "remote_uid", 1000, "remote_keytab_from", kdcCode + ":KEYTAB_ARCHIVE"));
            assertThat(folder.error()).as("step 6: the folder, " + folder.text()).isFalse();
            assertThat(folder.text()).as("step 6: its keytab in no answer").doesNotContain(archiveKeytab);
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(10))).as("step 6: its mount settled")
                .isTrue();
            assertThat(FakeRemoteMounts.KEYTABS).as("step 6: its ticket fetched with the app's keytab")
                .containsEntry(PREFIX + tag + " 1000 archive@EXAMPLE.TEST", archiveKeytab);
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", "other-" + tag,
                "remote_kind", "nfs", "remote_address", "nas.example.test", "remote_path", "/volume1/other",
                "remote_options", "sec=krb5p", "remote_principal", "archive@EXAMPLE.TEST", "remote_uid", 1000,
                "remote_keytab_from", kdcCode + ":KEYTAB_OTHER")), "step 6: a folder's secret the app does not keep",
                "keeps no keytab under KEYTAB_OTHER");
        } finally {
            // The server answers nothing, so its apps' rows go as rows (what names them first), a create it refused
            // halfway included.
            for (Row app : Models.get(InstanceModel.class).find().withTrashed().noCache()
                    .where(InstanceModel.HOST_ID.eq(serverId)).all()) {
                int id = app.get(InstanceModel.ID);
                HardDeletes.where(Models.get(PortAllocationModel.class), Criteria.and(
                    PortAllocationModel.OWNER_ID.eq(id),
                    PortAllocationModel.OWNER_MODEL.eq(InstanceModel.MODEL_ID.toString())));
                HardDeletes.where(Models.get(InstanceVariableModel.class), InstanceVariableModel.INSTANCE_ID.eq(id));
                HardDeletes.where(Models.get(InstanceFileModel.class), InstanceFileModel.INSTANCE_ID.eq(id));
                HardDeletes.where(Models.get(InstanceVolumeModel.class), InstanceVolumeModel.INSTANCE_ID.eq(id));
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
            if (person != null) {
                Models.get(UserModel.class).delete(person);
            }
            HardDeletes.where(Models.get(SharedFolderModel.class), SharedFolderModel.SERVER_ID.eq(serverId));
            FakeRemoteMounts.uninstall();
            FakeHostVolumes.uninstall();
            HostFixtures.remove(serverId);
        }
    }

    /**
     * A remote Docker server the template's create takes (admitted, measured, a quota-capable volume root) whose name
     * resolves nowhere: its apps never run, and a local bind probe of the Kerberos ports never asks this machine.
     */
    private static int server(String name) {
        Row row = Models.get(HostModel.class).createEmptyRow();
        row.set(HostModel.NAME, name);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.SSH_TARGET, "root@" + name + ".test");
        Models.get(HostModel.class).save(row);
        int id = row.get(HostModel.ID);
        HostFixtures.setVolumeRootKind(id, HostFixtures.btrfs());
        HostFixtures.admitDockerHost(id, 16384);
        return id;
    }

    private static int plainApp(String name, int serverId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }
}
