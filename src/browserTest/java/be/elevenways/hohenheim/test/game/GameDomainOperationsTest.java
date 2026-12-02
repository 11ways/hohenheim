package be.elevenways.hohenheim.test.game;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.game.GameDomainOperations;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimAppPartToolsTest;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.HohenheimMcpTest;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.TestWorkloads;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static be.elevenways.hohenheim.test.TestAccessContexts.contextFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The game-domain mapping writes as the admin entry runs them: create, update and delete are operations over the
 * GameDomains funnel, the update reviewed against the mapping's lock version; and a backend made by tools alone joins
 * a proxy whose config file is the operator's, Hohenheim writing only its servers and forced hosts into it.
 */
class GameDomainOperationsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "game-ops-";

    private static int domainId;
    private static int backendId;
    private static int proxyId;
    private static AccessContext operator;
    private static AccessContext tenant;

    @BeforeAll
    static void fixtures() {
        var sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, PREFIX + "site");
        site.set(SiteModel.SLUG, PREFIX + "site");
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        sites.save(site);

        var domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, "play.game-ops.test");
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domains.save(domain);
        domainId = domain.get(SiteDomainModel.ID);

        backendId = instance(PREFIX + "backend");
        proxyId = proxy(PREFIX + "proxy", "/data");
        // The proxy's own velocity.toml, as its template ships it: Hohenheim writes into it and never makes one.
        configFile(proxyId, "/data/velocity.toml", "bind = \"0.0.0.0:25577\"\n\n[servers]\n\n[forced-hosts]\n");

        Row admin = Models.get(UserModel.class).find().where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        operator = contextFor(new UserPrincipal(admin.get(UserModel.ID), "Test Admin"));
        tenant = contextFor(new UserPrincipal(ApiSupport.user(PREFIX + "tenant@hohenheim.local"), "Game Tenant"));
    }

    @Test
    void aMappingIsWrittenThroughItsOperationsAndReviewedAgainstItsVersion() {
        // 1. The operator's create runs the funnel: the mapping is stored at version 0, its backend joins the proxy
        //    under the app's name and the proxy's file is written.
        Integer created = OperationPipeline.invoke(OperationRequest.of(GameDomainOperations.CREATE,
                ZenitPlacementSurface.HTTP_API)
            .caller(operator)
            .form(form(true))).value();
        assertThat(created).as("step 1: the create answers the new mapping's id").isNotNull();
        int mappingId = created;
        assertThat((Integer) mapping(mappingId).get(GameDomainModel.VERSION))
            .as("step 1: a new mapping starts at version 0").isEqualTo(0);
        assertThat((String) generatedConfig().get(InstanceFileModel.CONTENT))
            .as("step 1: the funnel wrote the proxy's backend and forced host")
            .contains("\"play.game-ops.test\" = [\"game-ops-backend\"]");

        // 2. A caller without the admin panel's access is refused at admission, and the mapping is untouched.
        Throwable refused = catchThrowable(() -> update(tenant, mappingId, 0, false));
        assertThat(refused)
            .as("step 2: a tenant cannot run the admin update")
            .isInstanceOfSatisfying(DomainRefusal.class,
                refusal -> assertThat(refusal.is(ZenitRefusalReason.FORBIDDEN)).isTrue());
        assertThat((Boolean) mapping(mappingId).get(GameDomainModel.ENABLED))
            .as("step 2: the switch is unchanged").isTrue();

        // 3. A concurrent save moves the mapping to version 1; an edit reviewed at version 0 refuses as stale.
        Row concurrent = mapping(mappingId);
        concurrent.set(GameDomainModel.ENABLED, false);
        Models.get(GameDomainModel.class).save(concurrent);
        assertThat((Integer) mapping(mappingId).get(GameDomainModel.VERSION))
            .as("step 3: the concurrent save counted").isEqualTo(1);
        Throwable stale = catchThrowable(() -> update(operator, mappingId, 0, true));
        assertThat(stale)
            .as("step 3: the stale edit is refused")
            .isInstanceOfSatisfying(DomainRefusal.class,
                refusal -> assertThat(refusal.is(ZenitRefusalReason.STALE)).isTrue());
        assertThat((Boolean) mapping(mappingId).get(GameDomainModel.ENABLED))
            .as("step 3: the stale edit wrote nothing").isFalse();

        // 4. The same edit reviewed at the current version saves and counts.
        update(operator, mappingId, 1, true);
        assertThat((Boolean) mapping(mappingId).get(GameDomainModel.ENABLED))
            .as("step 4: the reviewed edit saved").isTrue();
        assertThat((Integer) mapping(mappingId).get(GameDomainModel.VERSION))
            .as("step 4: and moved the version on").isEqualTo(2);

        // 5. The delete removes the mapping; its proxy's file stays, the backend on it, no forced host left.
        OperationPipeline.invoke(OperationRequest.of(GameDomainOperations.DELETE, ZenitPlacementSurface.HTTP_API)
            .caller(operator)
            .subjects(List.of(mapping(mappingId))));
        assertThat(Models.get(GameDomainModel.class).findById(mappingId))
            .as("step 5: the mapping is gone").isNull();
        assertThat((String) generatedConfig().get(InstanceFileModel.CONTENT))
            .as("step 5: its proxy's file keeps the backend, a backend in its own right, and no forced host")
            .contains("game-ops-backend = \"").doesNotContain("play.game-ops.test");
    }

    /** The head of his velocity.toml, up to its servers header: his, kept byte for byte. */
    private static final String HIS_HEAD = """
        # Blackblock proxy. Every line here is mine.
        config-version = "2.6"
        bind = "0.0.0.0:25577"
        motd = "<#09add3>Blackblock"
        online-mode = true
        player-info-forwarding-mode = "modern"
        forwarding-secret-file = "forwarding.secret"
        kick-existing-players = true
        ping-passthrough = "DISABLED"

        [servers]
        """;

    /** Between the two tables Hohenheim writes: his comment leading into forced hosts. */
    private static final String HIS_MIDDLE = """

        # Forced hosts follow.
        [forced-hosts]
        """;

    /** The rest of his file: advanced settings and a comment, kept byte for byte. */
    private static final String HIS_TAIL = """

        [advanced]
        compression-level = 9
        tcp-fast-open = true
        bungee-plugin-message-channel = true
        # end of my file
        """;

    /** The path a Fabric backend's FabricProxy-Lite mod reads its secret from, under the image's data root. */
    private static final String FABRIC_FILE = "/home/container/config/FabricProxy-Lite.toml";

    /** Where an imported proxy keeps its velocity.toml: its data volume is mounted at /home/container. */
    private static final String HIS_CONFIG = "/home/container/velocity.toml";

    /** The secret file his velocity.toml names, beside it in the same volume. */
    private static final String HIS_SECRET = "/home/container/forwarding.secret";

    /** Paper's own file under the Fabric template's data root, which a Fabric server never reads. */
    private static final String PAPER_FILE = "/home/container/config/paper-global.yml";

    /**
     * The Fabric template's own package: the variable its server takes the proxy's secret in, and Paper's file, which
     * only a Paper server reads.
     */
    private static final String FABRIC_PACKAGE = """
        {"v": 1, "name": "Fabric behind Velocity", "proxy_secret": [
          {"variable": "VELOCITY_FORWARDING_SECRET", "label": "FabricProxy-Lite reads it from its config file."}],
         "files": [{"volume": "data", "file": "config/paper-global.yml", "format": "hohenheim:yaml",
                    "owns": ["proxies.velocity.secret"], "when": {"TYPE": ["PAPER"]}}]}
        """;

    @Test
    void aFabricBackendJoinsAnOperatorsProxyByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = HohenheimMcpTest.letters();
        McpHttpSession admin = HohenheimMcpTest.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        AccessContext reader = TenantConduits.operator();
        String secret = "his-forwarding-secret-" + tag;
        String proxyName = PREFIX + "his-proxy-" + tag;
        int proxy = proxy(proxyName, "/home/container");
        Row proxySecret = Models.get(InstanceVariableModel.class).createEmptyRow();
        proxySecret.set(InstanceVariableModel.INSTANCE_ID, proxy);
        proxySecret.set(InstanceVariableModel.KEY, "FORWARDING_SECRET");
        proxySecret.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        proxySecret.set(InstanceVariableModel.SECRET_VALUE, secret);
        Models.get(InstanceVariableModel.class).save(proxySecret);
        String strayCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, instance(PREFIX + "stray-" + tag), reader);
        String unmountedCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID,
            proxy(PREFIX + "unmounted-" + tag, null), reader);
        String proxyCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, proxy, reader);
        String creative = "creative-" + tag + ".proxyjoin.test";
        String heliodor = "heliodor-" + tag + ".proxyjoin.test";
        String creativeCode = HohenheimMcpTest.code(SiteDomainModel.MODEL_ID, domain(creative), reader);
        String heliodorCode = HohenheimMcpTest.code(SiteDomainModel.MODEL_ID, domain(heliodor), reader);
        List<String> answers = new ArrayList<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // The Fabric template declares a volume: an app made from it needs a host whose volumes can quota, and its
            // create makes the folder there, on a hermetic storage.
            HostFixtures.giveLocalVolumeQuota();
            FakeHostVolumes.install();
            // 1. Refused in words, nothing written: an app whose package declares no proxy file takes no backends,
            //    and a proxy lacking the volume its package keeps velocity.toml in has no file to write.
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", strayCode, "name", "lobby",
                "backend_app", unmountedCode))).as("step 1: an app that is no proxy")
                .contains("takes no backends: its game package declares no proxy file");
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", unmountedCode, "name", "lobby",
                "backend_app", strayCode))).as("step 1: a proxy without its data volume")
                .contains("has no volume named data, where its game package keeps velocity.toml");

            //    His velocity.toml and the secret file it names, set as the proxy's config files by tool before any
            //    game address, in its data volume at /home/container: stored as he wrote it, his own server list and
            //    forced host included.
            String his = HIS_HEAD + "# Old entries.\nlobby = \"127.0.0.1:30066\"\ntry = [\"lobby\"]\n" + HIS_MIDDLE
                + "\"creative.blackblock.rocks\" = [\"creative\", \"lobby\"]\n" + HIS_TAIL;
            answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode,
                "path", HIS_CONFIG, "content", his), "step 1"));
            answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode,
                "path", HIS_SECRET, "content", "{{FORWARDING_SECRET}}"), "step 1"));
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 1: stored as he wrote it").isEqualTo(his);

            // 2. A "Fabric behind Velocity" template by tools alone: its image and data root, the mod's config file
            //    naming the backend's forwarding secret variable, and an environment value naming it too; Paper's
            //    own file beside it, for a server of that template running Paper.
            String template = HohenheimAppPartToolsTest.codeIn(called(admin, "template_set", Map.of(
                "name", PREFIX + "fabric-" + tag, "kind", "docker_container", "readiness_kind", "console_line",
                "readiness_line", ")! For help, type", "stop_command", "stop"), "step 2"), "TP");
            answers.add(called(admin, "app_docker_container_set", Map.of("template", template,
                "image", "ghcr.io/rikodev/pterodactyl-graalvm", "tag", "22-JDK",
                "game_package", FABRIC_PACKAGE, "request", UUID.randomUUID().toString()), "step 2"));
            answers.add(called(admin, "template_volume_set", Map.of("template", template, "name", "data",
                "container_path", "/home/container"), "step 2"));
            answers.add(called(admin, "config_file_set", Map.of("owner", template, "path", FABRIC_FILE,
                "content", "hackOnlineMode = true\nsecret = \"{{VELOCITY_FORWARDING_SECRET}}\"\n"),
                "step 2"));
            answers.add(called(admin, "config_file_set", Map.of("owner", template, "path", PAPER_FILE,
                "content", "proxies:\n  velocity:\n    secret: \"{{VELOCITY_FORWARDING_SECRET}}\"\n"), "step 2"));
            answers.add(called(admin, "variable_set", Map.of("owner", template, "set", List.of(Map.of(
                "key", "FABRIC_PROXY_SECRET", "value", "{{VELOCITY_FORWARDING_SECRET}}"), Map.of("key", "TYPE",
                "value", "FABRIC"))), "step 2"));
            answers.add(called(admin, "app_create_from_template", Map.of("template", template,
                "name", PREFIX + "heliodor-" + tag), "step 2"));
            int templateId = HohenheimAppPartToolsTest.keyOf(InstanceTemplateModel.MODEL_ID, template);
            int fabric = Objects.requireNonNull(Models.get(InstanceModel.class).find()
                .where(InstanceModel.TEMPLATE_ID.eq(templateId)).first(), "step 2: an app from the template")
                .get(InstanceModel.ID);
            assertThat(Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(fabric))
                .and(InstanceFileModel.CONTAINER_PATH.eq(PAPER_FILE)).first())
                .as("step 2: THE ASSERTION, a Fabric server keeps no record of Paper's file").isNull();
            String fabricCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, fabric, reader);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, fabric);

            // 3. A game address puts it behind his proxy, as a backend named after the app: his entries stay, his
            //    own server and forced host among them, Hohenheim's are added beside them, and the backend receives
            //    the secret his file names, in the variable its package declares, which its mod's file at its own
            //    data root and its environment read.
            String routed = called(admin, "game_address_set", Map.of("address", creativeCode,
                "backend_app", fabricCode, "proxy_app", proxyCode), "step 3");
            answers.add(routed);
            String mapping = HohenheimAppPartToolsTest.codeIn(routed, "GD");
            String name = PREFIX + "heliodor-" + tag;
            String hisServer = "# Old entries.\nlobby = \"127.0.0.1:30066\"\n";
            String hisHost = "\"creative.blackblock.rocks\" = [\"creative\", \"lobby\"]\n";
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 3: his lines kept, Hohenheim's entries added")
                .isEqualTo(HIS_HEAD + hisServer + name + " = \"" + handle + ":25565\"\ntry = [\"lobby\", \"" + name
                    + "\"]\n" + HIS_MIDDLE + hisHost + "\"" + creative + "\" = [\"" + name + "\"]\n" + HIS_TAIL);
            Map<String, String> fabricVariables = new InstanceVariables().valuesFor(fabric);
            assertThat(fabricVariables.get("VELOCITY_FORWARDING_SECRET"))
                .as("step 3: the backend holds the proxy's secret").isEqualTo(secret);
            Row modFile = Objects.requireNonNull(Models.get(InstanceFileModel.class).find()
                .where(InstanceFileModel.INSTANCE_ID.eq(fabric))
                .and(InstanceFileModel.CONTAINER_PATH.eq(FABRIC_FILE)).first(), "step 3: the mod's file");
            assertThat(InstanceVariables.substitute(modFile.get(InstanceFileModel.CONTENT), fabricVariables))
                .as("step 3: the mod's file stages with the secret in it")
                .isEqualTo("hackOnlineMode = true\nsecret = \"" + secret + "\"\n");
            assertThat(RawValues.map(new InstanceService().resolve(fabric).settings()
                    .get(InstanceKindFields.ENVIRONMENT_VARIABLES)).get("FABRIC_PROXY_SECRET"))
                .as("step 3: and its environment carries it under the mod's own name").isEqualTo(secret);

            // 4. Two more changes, a new port on its backend and a second address: his lines stay byte for byte, and
            //    the answer says where Hohenheim wrote, when the proxy reads it and how the backend takes the secret.
            String told = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", name,
                "port", 25570), "step 4");
            answers.add(told);
            assertThat(told).as("step 4: the proxy has no container, so its file waits for its next deploy")
                .contains("Written for " + HIS_CONFIG + " of " + proxyName + ", which has no container now");
            assertThat(told).as("step 4: the backend takes the secret his file names, in its package's variable")
                .contains(name + " (" + name + " on " + proxyName + ") gets the forwarding secret " + proxyName
                    + " reads from " + HIS_SECRET + ", in its variable VELOCITY_FORWARDING_SECRET, at its next start.")
                .contains("FabricProxy-Lite reads it from its config file.");
            answers.add(called(admin, "game_address_set", Map.of("address", heliodorCode,
                "backend_app", fabricCode, "proxy_app", proxyCode), "step 4"));
            String servers = name + " = \"" + handle + ":25570\"\n";
            String hosts = "\"" + creative + "\" = [\"" + name + "\"]\n\"" + heliodor + "\" = [\"" + name + "\"]\n";
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 4: after two changes his lines are still his")
                .isEqualTo(HIS_HEAD + hisServer + servers + "try = [\"lobby\", \"" + name + "\"]\n" + HIS_MIDDLE
                    + hisHost + hosts + HIS_TAIL);

            // 5. He edits his file by tool again: his new motd and his own new server are kept, Hohenheim's entries
            //    written on the same save, and a file Hohenheim cannot read is refused naming its line, the stored
            //    file untouched.
            String edited = HIS_HEAD.replace("<#09add3>Blackblock", "Blackblock on Hohenheim");
            answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode,
                "path", HIS_CONFIG, "content", edited + "stale = \"x:1\"\n" + HIS_MIDDLE
                    + HIS_TAIL), "step 5"));
            String rewritten = edited + "stale = \"x:1\"\n" + servers + "try = [\"" + name + "\"]\n" + HIS_MIDDLE
                + hosts + HIS_TAIL;
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 5: his edit kept, Hohenheim's entries on the same save")
                .isEqualTo(rewritten);
            McpHttpSession.Answer unreadable = admin.call("config_file_set", Map.of("owner", proxyCode,
                "path", HIS_CONFIG, "content", "motd = \"\"\"never closed\n"));
            assertThat(unreadable.error()).as("step 5: " + unreadable.text()).isTrue();
            assertThat(unreadable.text()).as("step 5: the refusal names the line").contains("line 1");
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 5: the stored file is untouched")
                .isEqualTo(rewritten);

            // 6. The forwarding secret is in no stored proxy file, no recorded change and no tool answer; the proxy's
            //    history says in words which backend was written where, on which port and whether it is tried.
            int proxyFileId = Objects.requireNonNull(Models.get(InstanceFileModel.class).find()
                .where(InstanceFileModel.INSTANCE_ID.eq(proxy))
                .and(InstanceFileModel.CONTAINER_PATH.eq(HIS_CONFIG)).first())
                .get(InstanceFileModel.ID);
            assertThat(proxyFile(proxy, HIS_CONFIG)).as("step 6: not in the file").doesNotContain(secret);
            Map<String, Object> written = RecordedChanges.of(Models.get(InstanceModel.class), proxy).stream()
                .map(recorded -> recorded.fact(HohenheimActivityAction.PROXY_BACKEND_WRITTEN))
                .filter(Objects::nonNull).reduce((first, last) -> last).orElse(Map.of());
            assertThat(written).as("step 6: the proxy's last backend write, in words")
                .containsEntry("name", name).containsEntry("app", name).containsEntry("tried", true)
                .containsEntry("path", HIS_CONFIG);
            assertThat(String.valueOf(written.get("port"))).as("step 6: on its new port").isEqualTo("25570");
            assertThat(String.valueOf(RecordedChanges.of(Models.get(InstanceFileModel.class), proxyFileId))
                + RecordedChanges.of(Models.get(InstanceModel.class), proxy)
                + RecordedChanges.of(Models.get(GameDomainModel.class),
                    HohenheimAppPartToolsTest.keyOf(GameDomainModel.MODEL_ID, mapping)))
                .as("step 6: not in the recorded changes").doesNotContain(secret);
            assertThat(String.join("\n", answers)).as("step 6: not in an answer").doesNotContain(secret);
        } finally {
            FakeHostVolumes.uninstall();
            local.restore();
            for (Row made : Models.get(GameDomainModel.class).findByProxyId(proxy)) {
                GameDomains.deleteAuthorized(operator, made.get(GameDomainModel.ID));
            }
        }
    }

    @Test
    void hisVelocityFileIsRebuiltByToolsAlone() {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = HohenheimMcpTest.letters();
        McpHttpSession admin = HohenheimMcpTest.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        AccessContext reader = TenantConduits.operator();
        String secret = "blackblock-forwarding-secret-" + tag;
        int proxy = proxy(PREFIX + "blackblock-" + tag, "/home/container");
        Row proxySecret = Models.get(InstanceVariableModel.class).createEmptyRow();
        proxySecret.set(InstanceVariableModel.INSTANCE_ID, proxy);
        proxySecret.set(InstanceVariableModel.KEY, "FORWARDING_SECRET");
        proxySecret.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        proxySecret.set(InstanceVariableModel.SECRET_VALUE, secret);
        Models.get(InstanceVariableModel.class).save(proxySecret);
        configFile(proxy, HIS_SECRET, "{{FORWARDING_SECRET}}");
        String proxyCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, proxy, reader);
        int otherProxy = proxy(PREFIX + "other-proxy-" + tag, "/data");
        configFile(otherProxy, "/data/velocity.toml", "[servers]\n\n[forced-hosts]\n");
        String otherProxyCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, otherProxy, reader);
        int lobby = instance(PREFIX + "lobby-" + tag);
        int heliodor = instance(PREFIX + "heliodor-" + tag);
        int creative = instance(PREFIX + "creative-" + tag);
        int gypsum = instance(PREFIX + "gypsum-" + tag);
        int nether = instance(PREFIX + "nether-" + tag);
        String heliodorCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, heliodor, reader);
        String creativeCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, creative, reader);
        String gypsumCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, gypsum, reader);
        String netherCode = HohenheimMcpTest.code(InstanceModel.MODEL_ID, nether, reader);
        String lobbyHost = "lobby-" + tag + ".blackblock.test";
        String creativeHost = "creative-" + tag + ".blackblock.test";
        int lobbyDomain = domain(lobbyHost);
        String creativeAddress = HohenheimMcpTest.code(SiteDomainModel.MODEL_ID, domain(creativeHost), reader);
        String extraAddress = HohenheimMcpTest.code(SiteDomainModel.MODEL_ID,
            domain("nether-" + tag + ".blackblock.test"), reader);
        List<String> answers = new ArrayList<>();
        GameProxyBackendModel backends = Models.get(GameProxyBackendModel.class);
        try {
            // 1. His velocity.toml is set as the proxy's config file by tool, stored as he wrote it.
            String his = HIS_HEAD + "lobby = \"127.0.0.1:30066\"\ntry = [\"lobby\"]\n" + HIS_MIDDLE
                + "\"creative.blackblock.rocks\" = [\"creative\", \"lobby\"]\n" + HIS_TAIL;
            answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode,
                "path", HIS_CONFIG, "content", his), "step 1"));
            assertThat(proxyFile(proxy)).as("step 1: stored as he wrote it").isEqualTo(his);

            // 2. The upgrade: his lobby was routed before backends had names, so M010 left it as backend-<id>, and
            //    an address routed to it again finds it under that name. Renaming it to lobby is refused in words:
            //    lobby is his own server line, never Hohenheim's to take; renamed to spawn, the forced host follows.
            Row upgraded = backends.createEmptyRow();
            upgraded.set(GameProxyBackendModel.PROXY_INSTANCE_ID, proxy);
            upgraded.set(GameProxyBackendModel.BACKEND_INSTANCE_ID, lobby);
            upgraded.set(GameProxyBackendModel.NAME, "backend-" + lobby);
            backends.save(upgraded);
            Row lobbyMapping = Models.get(GameDomainModel.class).createEmptyRow();
            lobbyMapping.set(GameDomainModel.SITE_DOMAIN_ID, lobbyDomain);
            lobbyMapping.set(GameDomainModel.BACKEND_INSTANCE_ID, lobby);
            lobbyMapping.set(GameDomainModel.PROXY_INSTANCE_ID, proxy);
            lobbyMapping.set(GameDomainModel.ENABLED, true);
            GameDomains.applyAuthorized(operator, lobbyMapping);
            assertThat(proxyFile(proxy)).as("step 2: the upgraded backend keeps the name his file carried")
                .contains("\"" + lobbyHost + "\" = [\"backend-" + lobby + "\"]")
                .contains("backend-" + lobby + " = \"" + handle(lobby) + ":25565\"");
            String hisLobby = refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode,
                "name", "backend-" + lobby, "new_name", "lobby", "tried", false));
            assertThat(hisLobby).as("step 2: his lobby is his").contains("lobby is already in " + HIS_CONFIG + " of "
                + PREFIX + "blackblock-" + tag + " as the proxy's own entry, which Hohenheim never changes");
            assertThat(proxyFile(proxy)).as("step 2: his lobby line kept, nothing renamed")
                .contains("lobby = \"127.0.0.1:30066\"\n").contains("backend-" + lobby + " = ");
            String renamed = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode,
                "name", "backend-" + lobby, "new_name", "spawn", "tried", false), "step 2");
            answers.add(renamed);
            assertThat(renamed).as("step 2: the answer names the backend by its new name on the proxy")
                .contains("(spawn on " + PREFIX + "blackblock-" + tag + ")");
            assertThat(proxyFile(proxy)).as("step 2: renamed, the forced host follows")
                .contains("\"" + lobbyHost + "\" = [\"spawn\"]").doesNotContain("backend-" + lobby);

            // 3. His other backends by tool, under his names: heliodor on its own port, creative left out of the try
            //    list, gypsum. A position counts in the WHOLE try line: 0 puts heliodor before his lobby, 1 right
            //    after it, so players are tried on his lobby, then heliodor, gypsum.
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                "backend_app", heliodorCode, "port", 25570), "step 3"));
            String plain = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "creative",
                "backend_app", creativeCode, "tried", false), "step 3");
            answers.add(plain);
            assertThat(plain).as("step 3: an app whose package declares no way to take the secret is told so")
                .contains("gets no forwarding secret: its game package declares no way for its server to take one")
                .contains("Hohenheim installs no mods.");
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "gypsum",
                "backend_app", gypsumCode), "step 3"));
            String first = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                "position", 0), "step 3");
            answers.add(first);
            assertThat(first).as("step 3: THE ASSERTION, position 0 is first of all, before his names")
                .contains("The try line of " + PREFIX + "blackblock-" + tag
                    + " now reads: try = [\"heliodor\", \"lobby\", \"gypsum\"]");
            String second = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                "position", 1), "step 3");
            answers.add(second);
            assertThat(second).as("step 3: position 1 right after his lobby, the answer saying the line as written")
                .contains("The try line of " + PREFIX + "blackblock-" + tag
                    + " now reads: try = [\"lobby\", \"heliodor\", \"gypsum\"]");
            // 3b. A position GIVEN equal to the stored one is a place asked for all the same (it moved nothing after
            //     brief F13: the form re-sends the stored position, so equal read as not asked). Heliodor's stored rank
            //     among Hohenheim's backends is not its whole-line place, so asking for that number moves it there.
            Integer storedPlace = backends.findPair(proxy, heliodor).get(GameProxyBackendModel.POSITION);
            assertThat(storedPlace).as("fixture: its stored rank is not its whole-line place").isNotNull()
                .isNotEqualTo(1);
            List<String> asked = new ArrayList<>(List.of("\"lobby\"", "\"gypsum\""));
            asked.add(Math.min(storedPlace, 2), "\"heliodor\"");
            String same = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                "position", storedPlace), "step 3b");
            answers.add(same);
            assertThat(same).as("step 3b: THE ASSERTION, the given place is applied")
                .contains("The try line of " + PREFIX + "blackblock-" + tag + " now reads: try = ["
                    + String.join(", ", asked) + "]");
            assertThat(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                "position", 1), "step 3b"))
                .as("step 3b: and back right after his lobby").contains("now reads: try = [\"lobby\", \"heliodor\", "
                    + "\"gypsum\"]");

            // 4. His creative address, forced onto creative with spawn to fall back on: the file is his real shape,
            //    his own server, try name, forced host, settings and comments untouched.
            String routed = called(admin, "game_address_set", Map.of("address", creativeAddress,
                "backend_app", creativeCode, "proxy_app", proxyCode, "fallbacks", List.of("spawn")), "step 4");
            answers.add(routed);
            String creativeMapping = HohenheimAppPartToolsTest.codeIn(routed, "GD");
            String hisServer = "lobby = \"127.0.0.1:30066\"\n";
            String hisHost = "\"creative.blackblock.rocks\" = [\"creative\", \"lobby\"]\n";
            String rest = line("heliodor", heliodor, 25570) + line("creative", creative, 25565)
                + line("gypsum", gypsum, 25565);
            String tried = "try = [\"lobby\", \"heliodor\", \"gypsum\"]\n";
            String hosts = "\"" + lobbyHost + "\" = [\"spawn\"]\n\"" + creativeHost + "\" = [\"creative\", \"spawn\"]\n";
            String shape = HIS_HEAD + hisServer + line("spawn", lobby, 25565) + rest + tried + HIS_MIDDLE + hisHost
                + hosts + HIS_TAIL;
            assertThat(proxyFile(proxy)).as("step 4: his proxy as he runs it").isEqualTo(shape);

            // 5. Refused in plain words, the file untouched: a taken name, a name the proxy cannot take, the try key,
            //    a fallback that is no backend of the proxy, and removing a backend an address routes to.
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "gypsum",
                "new_name", "spawn"))).as("step 5: a taken name").contains("already has a backend named spawn");
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "the nether",
                "backend_app", netherCode))).as("step 5: a name with a space").contains("the nether is no name");
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "try",
                "backend_app", netherCode))).as("step 5: the try key").contains("try is no name");
            assertThat(refusal(admin, "game_address_set", Map.of("code", creativeMapping,
                "fallbacks", List.of("nether")))).as("step 5: an unknown fallback")
                .contains("nether is no backend of this address's proxy");
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "creative",
                "remove", true))).as("step 5: a routed backend, naming the address that routes to it")
                .contains("The game address " + creativeMapping + " (" + creativeHost + ") still routes to creative");
            //    His file brought back by hand with his own gypsum: a backend of Hohenheim's under that name is named
            //    by its code, to be renamed by tool, never a failed push.
            String gypsumBackend = HohenheimMcpTest.code(GameProxyBackendModel.MODEL_ID,
                backends.findPair(proxy, gypsum).get(GameProxyBackendModel.ID), reader);
            assertThat(refusal(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                "content", shape.replace(line("gypsum", gypsum, 25565), "gypsum = \"10.0.0.9:25565\"\n"))))
                .as("step 5: THE ASSERTION, the clash named on Hohenheim's record")
                .contains("Hohenheim's backend " + gypsumBackend + " has that name too")
                .contains("rename " + gypsumBackend + " with proxy_backend_set new_name");
            //    A refused write touches no daemon: with both containers running, a new backend under his own name
            //    makes no link network and attaches nothing.
            FakeDockerDaemon daemon = new FakeDockerDaemon();
            daemon.installContainerKind();
            try {
                daemon.seedRunning(handle(proxy));
                daemon.seedRunning(handle(nether));
                assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "lobby",
                    "backend_app", netherCode))).as("step 5: his lobby").contains("lobby is already in");
                assertThat(daemon.callCount("link-network:" + GameDomains.linkHandle(proxy, nether)))
                    .as("step 5: THE ASSERTION, no link network made").isZero();
                assertThat(daemon.linkNetworksOf(handle(proxy))).as("step 5: and the proxy joined nothing").isEmpty();
            } finally {
                FakeDockerDaemon.restore();
                daemon.close();
            }
            assertThat(proxyFile(proxy)).as("step 5: nothing refused changed the file").isEqualTo(shape);

            // 6. A rename reaches the fallbacks; renamed back, the file is as it was, every line in its place: a
            //    renamed backend keeps its line.
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "spawn",
                "new_name", "hub"), "step 6"));
            assertThat(proxyFile(proxy)).as("step 6: the fallback follows the rename")
                .contains("\"" + creativeHost + "\" = [\"creative\", \"hub\"]");
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "hub",
                "new_name", "spawn"), "step 6"));
            assertThat(proxyFile(proxy)).as("step 6: his shape again, the renamed line where it stood")
                .isEqualTo(shape);

            // 7. The lists read as much with more backends and addresses.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) backends.getResolvedDatasource());
            String listed = called(admin, "list", Map.of("kind", "proxy_backend"), "step 7");
            assertThat(listed).as("step 7: the backends listed by name").contains("heliodor").contains("gypsum");
            called(admin, "list", Map.of("kind", "game_address"), "step 7");
            probe.reset();
            called(admin, "list", Map.of("kind", "proxy_backend"), "step 7");
            int backendReads = probe.roundTrips();
            probe.reset();
            called(admin, "list", Map.of("kind", "game_address"), "step 7");
            int addressReads = probe.roundTrips();
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", otherProxyCode, "name", "nether",
                "backend_app", netherCode), "step 7"));
            answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", otherProxyCode, "name", "spare",
                "backend_app", gypsumCode), "step 7"));
            String extraRouted = called(admin, "game_address_set", Map.of("address", extraAddress,
                "backend_app", netherCode, "proxy_app", otherProxyCode, "fallbacks", List.of("spare")), "step 7");
            answers.add(extraRouted);
            probe.reset();
            called(admin, "list", Map.of("kind", "proxy_backend"), "step 7");
            assertThat(probe.roundTrips()).as("step 7: two more backends, the same reads").isEqualTo(backendReads);
            probe.reset();
            called(admin, "list", Map.of("kind", "game_address"), "step 7");
            assertThat(probe.roundTrips()).as("step 7: one more address, the same reads").isEqualTo(addressReads);

            // 7b. A proxy's own backends and addresses, by its code: `of` reads the field naming the proxy app, though
            //     the backend app is an app too (rehearsal R7 answered "Unknown parameter 'of'").
            assertThat(called(admin, "list", Map.of("kind", "proxy_backend", "of", otherProxyCode), "step 7b"))
                .as("step 7b: THE ASSERTION, the other proxy's backends alone").contains("nether").contains("spare")
                .doesNotContain("heliodor").doesNotContain("creative");
            String extraMapping = HohenheimAppPartToolsTest.codeIn(extraRouted, "GD");
            assertThat(called(admin, "list", Map.of("kind", "game_address", "of", otherProxyCode), "step 7b"))
                .as("step 7b: its address alone").containsPattern(extraMapping + "(?![0-9])")
                .doesNotContainPattern(creativeMapping + "(?![0-9])");

            // 8. A trashed or removed app (destroy's cleanup) leaves nothing behind: its address and its backend go,
            //    and no fallback names it any more.
            GameDomains.deleteForInstance(lobby);
            assertThat(backends.findPair(proxy, lobby)).as("step 8: its backend is gone").isNull();
            assertThat((List<String>) Models.get(GameDomainModel.class).findById(
                    HohenheimAppPartToolsTest.keyOf(GameDomainModel.MODEL_ID, creativeMapping))
                .get(GameDomainModel.FALLBACKS)).as("step 8: no fallback names it").isEmpty();
            assertThat(proxyFile(proxy)).as("step 8: the file without it, his own entries kept")
                .isEqualTo(HIS_HEAD + hisServer + rest + tried + HIS_MIDDLE + hisHost + "\"" + creativeHost
                    + "\" = [\"creative\"]\n" + HIS_TAIL);

            // 9. Moving an address to another proxy is refused while its fallbacks are this proxy's; moved without
            //    them, it joins the other proxy as a backend there, and the creative backend stays on his proxy, a
            //    backend in its own right, with no forced host left on it.
            answers.add(called(admin, "game_address_set", Map.of("code", creativeMapping,
                "fallbacks", List.of("gypsum")), "step 9"));
            assertThat(refusal(admin, "game_address_set", Map.of("code", creativeMapping,
                "proxy_app", otherProxyCode))).as("step 9: its fallbacks are not the other proxy's")
                .contains("gypsum is no backend of this address's proxy");
            answers.add(called(admin, "game_address_set", Map.of("code", creativeMapping,
                "proxy_app", otherProxyCode, "fallbacks", List.of()), "step 9"));
            assertThat(backends.findPair(otherProxy, creative)).as("step 9: a backend on the other proxy").isNotNull();
            assertThat(proxyFile(proxy)).as("step 9: his proxy keeps creative, no forced host of Hohenheim's on it")
                .isEqualTo(HIS_HEAD + hisServer + rest + tried + HIS_MIDDLE + hisHost + HIS_TAIL);

            // 9b. His proxy running, its velocity.toml in its volume as his own (his owner, his mode) and no console
            //     open: an address given by its host name is routed by tool, and the create answers as a change
            //     does: written into his file in the container, and the running proxy asked to read it again,
            //     through the console the write opens. A host name nothing holds is refused in words.
            FakeDockerDaemon running = new FakeDockerDaemon();
            running.installContainerKind();
            running.streamConsoles();
            try {
                String proxyHandle = running.seedRunning(proxy);
                running.filesOf(proxyHandle).directory("/home").directory("/home/container", "1001:1001")
                    .file(HIS_CONFIG, proxyFile(proxy)).owned(HIS_CONFIG, "1001:1001", 0640);
                running.answerOnConsole(proxyHandle, "velocity reload", "Configuration successfully reloaded\n");
                String survival = "survival-" + tag + ".blackblock.test";
                domain(survival);
                assertThat(refusal(admin, "game_address_set", Map.of("address", "nowhere-" + tag + ".test",
                    "backend_app", heliodorCode, "proxy_app", proxyCode))).as("step 9b: a host name nothing holds,"
                    + " and how an address is made").contains("Nothing here is named nowhere-" + tag + ".test")
                    .contains("No hostname has that name: a hostname is made first, on an address (hostname_set");
                String byName = called(admin, "game_address_set", Map.of("address", survival,
                    "backend_app", heliodorCode, "proxy_app", proxyCode), "step 9b");
                answers.add(byName);
                assertThat(byName).as("step 9b: THE ASSERTION, the create says it was written and read again")
                    .contains(" created").contains("Written into " + HIS_CONFIG + " of " + PREFIX + "blackblock-"
                        + tag + ", and the running proxy was asked to read it again (velocity reload)");
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: in his file in the container")
                    .contains("\"" + survival + "\" = [\"heliodor\"]").contains("# end of my file");
                assertThat(running.filesOf(proxyHandle).ownerOf(HIS_CONFIG)).as("step 9b: his owner kept")
                    .isEqualTo("1001:1001");
                assertThat(running.filesOf(proxyHandle).modeOf(HIS_CONFIG)).as("step 9b: his mode kept")
                    .isEqualTo(0640);
                assertThat(Objects.requireNonNull(running.consoleOf(proxyHandle), "step 9b: a console was opened")
                    .stdinWrites()).as("step 9b: the reload typed once").containsExactly("velocity reload\n");

                //     A read of ONE backend says when his own file names it too, the clash every write is refused
                //     for (his file brought back by hand with his own gypsum where Hohenheim's stood); his file as it
                //     was, nothing is said.
                String held = running.filesOf(proxyHandle).text(HIS_CONFIG);
                running.filesOf(proxyHandle).file(HIS_CONFIG, held.replace(line("gypsum", gypsum, 25565),
                    "gypsum = \"10.0.0.9:25565\"\n"));
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: his own gypsum in it")
                    .contains("gypsum = \"10.0.0.9:25565\"");
                assertThat(called(admin, "read", Map.of("codes", List.of(gypsumBackend)), "step 9b"))
                    .as("step 9b: the clash on the record").contains("clash: The proxy's own file " + HIS_CONFIG
                        + " also has an entry named gypsum, its owner's");
                running.filesOf(proxyHandle).file(HIS_CONFIG, held);
                assertThat(called(admin, "read", Map.of("codes", List.of(gypsumBackend)), "step 9b"))
                    .as("step 9b: none without it").doesNotContain("clash:");

                //     His own edit by tool while the proxy runs: config_file_set writes his file in the container at
                //     once (found on the fresh-install rehearsal: it answered "changed: content" and the file stayed);
                //     a file_write that changes a line of Hohenheim's is refused naming it and the tools that change
                //     it, nothing written.
                String motd = held.replace("<#09add3>Blackblock", "Blackblock, edited by tool");
                String set = called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                    "content", motd), "step 9b");
                answers.add(set);
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG))
                    .as("step 9b: THE ASSERTION, his edit is in his file in the container").isEqualTo(motd);
                assertThat(set).as("step 9b: and the answer says so, the running proxy asked to read it again")
                    .contains("changed: content").contains("Written into " + HIS_CONFIG)
                    .contains("the running proxy was asked to read it again (velocity reload)");
                assertThat(set.split("Written into", -1)).as("step 9b: written said once (R6: twice)").hasSize(2);
                assertThat(set).as("step 9b: nothing carried in, no keys said kept (R6)").doesNotContain("keys kept")
                    .doesNotContain("kept its keys");
                String hohenheims = refusal(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", motd.replace(line("heliodor", heliodor, 25570), line("heliodor", heliodor, 25599))));
                assertThat(hohenheims).as("step 9b: a line of Hohenheim's is refused naming it and its tools")
                    .contains("heliodor in " + HIS_CONFIG).contains("proxy_backend_set or game_address_set");
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: nothing written")
                    .isEqualTo(motd);
                //     A set is judged against his file in the container, not Hohenheim's copy (brief F21: a set of the
                //     content the copy already held wrote nothing after his own file_write, and answered as if
                //     written): his hand edit, then the set of the copy's content writes it back with Hohenheim's
                //     keys, read again; the same set once more finds the file reading so, nothing written, said.
                String byHand = motd.replace("Blackblock, edited by tool", "Blackblock, edited by hand");
                answers.add(called(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", byHand), "step 9b"));
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: his hand edit in his file")
                    .isEqualTo(byHand);
                assertThat(proxyFile(proxy)).as("step 9b: never mirrored into Hohenheim's copy").isEqualTo(motd);
                String setAgain = called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                    "content", motd), "step 9b");
                answers.add(setAgain);
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG))
                    .as("step 9b: THE ASSERTION, the set of the copy's content is written, Hohenheim's keys in it")
                    .isEqualTo(motd).contains(line("heliodor", heliodor, 25570));
                assertThat(setAgain).as("step 9b: and the answer says so, read again")
                    .contains("Written into " + HIS_CONFIG)
                    .contains("the running proxy was asked to read it again (velocity reload)");
                int reloads = Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites().size();
                String setOnceMore = called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                    "content", motd), "step 9b");
                answers.add(setOnceMore);
                assertThat(setOnceMore).as("step 9b: THE ASSERTION, the file already reads so, said")
                    .contains("Already the same: " + HIS_CONFIG + ".").doesNotContain("Written into")
                    .doesNotContain("changed: content");
                assertThat(Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites())
                    .as("step 9b: nothing written, no reload typed").hasSize(reloads);

                //     Rehearsal R5's L1: his own forced host naming nothing but creative, a backend of Hohenheim's that
                //     no address of this proxy routes to, is his. His file_write of it is read again by the running
                //     proxy; creative cannot leave while the host names nothing else, and the refusal's advice holds:
                //     his file_write without it removes it, nothing kept back as Hohenheim's; by config_file_set he
                //     points it at his own lobby, then removes it; then creative leaves.
                String l1 = "l1-" + tag + ".blackblock.test";
                String l1Line = "\"" + l1 + "\" = [\"creative\"]\n";
                String withL1 = motd.replace(HIS_TAIL, l1Line + HIS_TAIL);
                String wroteL1 = called(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", withL1), "step 9b");
                answers.add(wroteL1);
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: his forced host in his file")
                    .isEqualTo(withL1);
                assertThat(wroteL1).as("step 9b: his own write is read again by the running proxy, as the answer says")
                    .contains("the running proxy was asked to read it again (velocity reload)");
                assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "creative",
                    "remove", true))).as("step 9b: creative cannot leave while his host names nothing else")
                    .contains("creative cannot leave").contains(l1).contains("remove them in that file (file_write)");
                String withoutL1 = called(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", motd), "step 9b");
                answers.add(withoutL1);
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG))
                    .as("step 9b: THE ASSERTION, his file_write removes his forced host").isEqualTo(motd);
                assertThat(withoutL1).as("step 9b: nothing kept back as Hohenheim's").doesNotContain("kept its keys");
                String toLobby = withL1.replace(l1Line, "\"" + l1 + "\" = [\"lobby\"]\n");
                answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                    "content", toLobby), "step 9b"));
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: pointed at his own lobby")
                    .isEqualTo(toLobby);
                answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                    "content", motd), "step 9b"));
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: config_file_set removes it")
                    .isEqualTo(motd);
                //     A forced host an address of Hohenheim's declares is Hohenheim's: a write lacking it gets it back,
                //     and says so.
                String survivalLine = "\"" + survival + "\" = [\"heliodor\"]\n";
                String keptBack = called(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", motd.replace(survivalLine, "")), "step 9b");
                answers.add(keptBack);
                assertThat(keptBack).as("step 9b: the address's forced host is kept, said").contains("kept its keys");
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: and written back")
                    .contains(survivalLine);
                //     The same write once more comes out byte-identical to his file, Hohenheim's line put back: one
                //     judgement for every lane, nothing written and no reload typed, said, and never "done" beside it
                //     (R6: it rewrote the file and reloaded the proxy; R7's R4: "done:" beside "Already the same").
                int reloadsBefore = Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites().size();
                String sameAgain = called(admin, "file_write", Map.of("code", proxyCode, "path", HIS_CONFIG,
                    "content", motd.replace(survivalLine, "")), "step 9b");
                answers.add(sameAgain);
                assertThat(sameAgain).as("step 9b: THE ASSERTION, an identical result is no write")
                    .contains("Already the same: " + HIS_CONFIG + ".").doesNotContain("Written into")
                    .doesNotContain("done:");
                assertThat(Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites())
                    .as("step 9b: and no reload typed").hasSize(reloadsBefore);
                answers.add(called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "creative",
                    "remove", true), "step 9b"));
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: creative left his file")
                    .doesNotContain(line("creative", creative, 25565));

                //     While its server does not answer, the address it is a forced host for is neither deleted nor
                //     renamed, in words naming that server; nothing changed.
                running.unreachable(proxyHandle);
                int survivalDomain = Objects.requireNonNull(Models.get(SiteDomainModel.class).find()
                    .where(SiteDomainModel.HOSTNAME.eq(survival)).first()).get(SiteDomainModel.ID);
                Throwable deleting = catchThrowable(() -> Models.get(SiteDomainModel.class).delete(
                    Models.get(SiteDomainModel.class).findById(survivalDomain)));
                assertThat(deleting).as("step 9b: a delete refused").isInstanceOf(Violations.class);
                assertThat(reader.text(((Violations) deleting).all().get(0).message()))
                    .as("step 9b: THE ASSERTION, saying which proxy's server does not answer")
                    .contains(survival + " is not deleted").contains("does not answer now");
                Row renaming = Models.get(SiteDomainModel.class).findById(survivalDomain);
                renaming.set(SiteDomainModel.HOSTNAME, "elsewhere-" + tag + ".blackblock.test");
                assertThat(catchThrowable(() -> Models.get(SiteDomainModel.class).save(renaming)))
                    .as("step 9b: a rename refused").isInstanceOf(Violations.class);
                assertThat((String) Models.get(SiteDomainModel.class).findById(survivalDomain)
                    .get(SiteDomainModel.HOSTNAME)).as("step 9b: the address unchanged").isEqualTo(survival);
                running.answers(proxyHandle);

                //     Stopped, the proxy takes the write in its file and reads it when it starts, as the answer says.
                running.stopOutside(proxyHandle);
                int typed = Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites().size();
                String stopped = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "heliodor",
                    "port", 25571), "step 9b");
                answers.add(stopped);
                assertThat(stopped).as("step 9b: a stopped proxy reads it when it starts")
                    .contains("which is not running: it reads it when it starts");
                assertThat(running.filesOf(proxyHandle).text(HIS_CONFIG)).as("step 9b: written all the same")
                    .contains("heliodor = \"" + handle(heliodor) + ":25571\"");
                assertThat(Objects.requireNonNull(running.consoleOf(proxyHandle)).stdinWrites())
                    .as("step 9b: and no reload typed").hasSize(typed);
            } finally {
                FakeDockerDaemon.restore();
                running.close();
            }

            // 9c. A backend whose removal would leave forced hosts of his own naming nothing is refused, naming them;
            //     with_forced_hosts=true takes them along, each named, and a forced host naming another server beside
            //     it only loses that one name, told.
            String only = "g-" + tag + ".example";
            String mixed = "mix-" + tag + ".example";
            String withHosts = proxyFile(proxy).replace(HIS_TAIL, "\"" + only + "\" = [\"gypsum\"]\n\"" + mixed
                + "\" = [\"gypsum\", \"lobby\"]\n" + HIS_TAIL);
            answers.add(called(admin, "config_file_set", Map.of("owner", proxyCode, "path", HIS_CONFIG,
                "content", withHosts), "step 9c"));
            assertThat(refusal(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "gypsum",
                "remove", true))).as("step 9c: THE ASSERTION, refused naming his host that names nothing else")
                .contains("gypsum cannot leave").contains(only).doesNotContain(mixed);
            assertThat(proxyFile(proxy)).as("step 9c: nothing changed").isEqualTo(withHosts);
            String along = called(admin, "proxy_backend_set", Map.of("proxy_app", proxyCode, "name", "gypsum",
                "remove", true, "with_forced_hosts", true), "step 9c");
            answers.add(along);
            assertThat(along).as("step 9c: each host it took along, and the one that lost a name, named")
                .contains("Also removed your forced host " + only)
                .contains("Your forced host " + mixed + " in " + HIS_CONFIG);
            assertThat(proxyFile(proxy)).as("step 9c: the file without gypsum and its host, his other host kept")
                .doesNotContain(only).doesNotContain("gypsum =")
                .contains("\"" + mixed + "\" = [\"lobby\"]").contains("try = [\"lobby\", \"heliodor\"]");

            // 10. The forwarding secret is in no stored proxy file, no recorded change and no tool answer.
            assertThat(proxyFile(proxy) + proxyFile(otherProxy, "/data/velocity.toml")).as("step 10: not in the files")
                .doesNotContain(secret);
            assertThat(String.valueOf(RecordedChanges.of(backends, backends.findPair(proxy, heliodor)
                    .get(GameProxyBackendModel.ID)))
                + RecordedChanges.of(Models.get(InstanceModel.class), proxy))
                .as("step 10: not in the recorded changes").doesNotContain(secret);
            assertThat(String.join("\n", answers)).as("step 10: not in an answer").doesNotContain(secret);
        } finally {
            for (int each : List.of(proxy, otherProxy)) {
                for (Row made : Models.get(GameDomainModel.class).findByProxyId(each)) {
                    GameDomains.deleteAuthorized(operator, made.get(GameDomainModel.ID));
                }
                for (Row made : backends.findByProxyId(each)) {
                    backends.delete(made);
                }
            }
        }
    }

    /** @return a refused call's text */
    private static String refusal(McpHttpSession session, String tool, Map<String, Object> arguments) {
        McpHttpSession.Answer answer = session.call(tool, arguments);
        assertThat(answer.error()).as(tool + " is refused: " + answer.text()).isTrue();
        return answer.text();
    }

    /** @return one backend's line of the proxy's file */
    private static String line(String name, int app, int port) {
        return name + " = \"" + handle(app) + ":" + port + "\"\n";
    }

    private static String handle(int app) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
    }

    /** @return the answer's text of a call that must succeed */
    private static String called(McpHttpSession session, String tool, Map<String, Object> arguments, String step) {
        McpHttpSession.Answer answer = session.call(tool, arguments);
        assertThat(answer.error()).as(step + ": " + tool + ": " + answer.text()).isFalse();
        return answer.text();
    }

    private static String proxyFile(int proxyId) {
        return proxyFile(proxyId, HIS_CONFIG);
    }

    private static String proxyFile(int proxyId, String path) {
        return Objects.requireNonNull(Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(proxyId))
            .and(InstanceFileModel.CONTAINER_PATH.eq(path)).first(), "the proxy file")
            .get(InstanceFileModel.CONTENT);
    }

    private static int domain(String hostname) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, hostname);
        site.set(SiteModel.SLUG, hostname.replace('.', '-'));
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(site);
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        Models.get(SiteDomainModel.class).save(domain);
        return domain.get(SiteDomainModel.ID);
    }

    private static void update(AccessContext caller, int mappingId, long reviewed, boolean enabled) {
        OperationPipeline.invoke(OperationRequest.of(GameDomainOperations.UPDATE, ZenitPlacementSurface.HTTP_API)
            .caller(caller)
            .subjects(List.of(mapping(mappingId)))
            .expectedVersion(reviewed)
            .form(form(enabled)));
    }

    private static Map<String, Object> form(boolean enabled) {
        return Map.of(
            "site_domain_id", String.valueOf(domainId),
            "backend_instance_id", String.valueOf(backendId),
            "proxy_instance_id", String.valueOf(proxyId),
            "enabled", String.valueOf(enabled));
    }

    private static Row mapping(int id) {
        return Models.get(GameDomainModel.class).findById(id);
    }

    private static Row generatedConfig() {
        return Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(proxyId))
            .and(InstanceFileModel.CONTAINER_PATH.eq("/data/velocity.toml"))
            .first();
    }

    private static int instance(String name) {
        var model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        model.save(row);
        return row.get(InstanceModel.ID);
    }

    /**
     * @param root where its data volume is mounted, null for a proxy declaring none
     * @return a proxy app as an imported one is: a container drawing from the Velocity package of its own
     */
    private static int proxy(String name, String root) {
        var model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.SETTINGS, new java.util.LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest",
            "game_package", GameTemplateSeeder.VELOCITY_PACKAGE)));
        model.save(row);
        int id = row.get(InstanceModel.ID);
        if (root != null) {
            TestWorkloads.declareVolumes(id, Map.of("data", root));
        }
        return id;
    }

    /** Gives the app a config file, as config_file_set stores one. */
    private static void configFile(int app, String path, String content) {
        Row file = Models.get(InstanceFileModel.class).createEmptyRow();
        file.set(InstanceFileModel.INSTANCE_ID, app);
        file.set(InstanceFileModel.CONTAINER_PATH, path);
        file.set(InstanceFileModel.MODE, "0644");
        file.set(InstanceFileModel.CONTENT, content);
        Models.get(InstanceFileModel.class).save(file);
    }
}
