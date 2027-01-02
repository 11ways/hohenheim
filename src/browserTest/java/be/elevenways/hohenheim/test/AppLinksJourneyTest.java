package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceLinkModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.AppLinks;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * App links through the real MCP endpoint over the fake Docker daemon: an app reaching another app of its server on
 * named ports of it, by a stable name, its refusals before anything changes, the link joined at once and again at every
 * deploy of either side (a one-shot before a deploy joining it too, under no name), read both ways in a read, a list
 * and the Network tab, a list reading the links once per page, the isolation sweep's inventory holding it, a removal
 * closing it at once, a project's person linking two apps of his project but no app of another, and a removed app
 * taking its links along.
 *
 * AIDEV-NOTE: the fake daemon holds membership and names, never packets: that A resolves and reaches B's port while a
 * third app does not is AppLinkLiveTest's proof on a real daemon.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppLinksJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "app-links-";

    @Test
    void anAppReachesAnotherByAStableNameUntilTheLinkOrEitherAppIsRemoved() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            FakeDockerDaemon daemon = apps.daemon();
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int mail = app(cleanUp, "mail-" + tag);
            int resolver = app(cleanUp, "resolver-" + tag);
            int third = app(cleanUp, "third-" + tag);
            String mailCode = McpCalls.code(InstanceModel.MODEL_ID, mail, operator);
            String resolverCode = McpCalls.code(InstanceModel.MODEL_ID, resolver, operator);
            String thirdCode = McpCalls.code(InstanceModel.MODEL_ID, third, operator);
            String name = resolverCode.toLowerCase() + AppLinks.NAME_ENDING;
            String network = AppLinks.linkHandle(mail, resolver);
            McpCalls.deployed(admin, mailCode, "step 0");
            McpCalls.deployed(admin, resolverCode, "step 0");
            McpCalls.deployed(admin, thirdCode, "step 0");

            // 1. Refused in words before anything changes: an app to itself, a port the reached app does not declare
            //    it listens on, an app on another server, an app whose driver has no link networks.
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches", mailCode, "ports", "8080")),
                "step 1: itself", "cannot be linked to itself");
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "ports", "53/udp")), "step 1: an undeclared port", "does not declare it listens on 53/udp");
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "ports", "99999")), "step 1: no port", "'99999' is no port");
            int elsewhere = HostFixtures.admittedDockerHost(PREFIX + "elsewhere-" + tag, 4096);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), elsewhere));
            int far = app(cleanUp, "far-" + tag);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(far))
                .assign(InstanceModel.HOST_ID, elsewhere).updateAll();
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches",
                    McpCalls.code(InstanceModel.MODEL_ID, far, operator), "ports", "8080")),
                "step 1: another server", "an app link joins two apps of one server");
            int vm = ApiSupport.instance(PREFIX + "vm-" + tag);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), vm));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(vm))
                .assign(InstanceModel.KIND, VmKind.ID.toString()).assign(InstanceModel.HOST_ID, HostModel.localHostId())
                .updateAll();
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches",
                    McpCalls.code(InstanceModel.MODEL_ID, vm, operator), "ports", "8080")),
                "step 1: no link networks", "without link networks");
            assertThat(Models.get(InstanceLinkModel.class).findTouching(List.of(mail, resolver, far, vm)))
                .as("step 1: nothing was written").isEmpty();
            assertThat(daemon.linkMembersOf(network)).as("step 1: no network was made").isEmpty();

            // 2. An operator links the mail app to the resolver on its declared port: in effect at once, both
            //    containers on one link network, the resolver answering to its stable name there, the third app not.
            McpHttpSession.Answer linked = admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "ports", "8080"));
            assertThat(linked.error()).as("step 2: " + linked.text()).isFalse();
            assertThat(linked.text()).as("step 2: the name, the ports and what is open")
                .contains("reached as " + name + " on 8080/tcp").contains("in effect now")
                .contains("every port, both ways").contains("No other app");
            assertThat(daemon.linkMembersOf(network)).as("step 2: exactly the two apps' containers")
                .containsExactlyInAnyOrder(container(mail), container(resolver)).doesNotContain(container(third));
            assertThat(daemon.aliasesOf(network, container(resolver))).as("step 2: the resolver's name")
                .containsExactly(name);
            assertThat(daemon.aliasesOf(network, container(mail))).as("step 2: the mail app is reached by none")
                .isEmpty();
            assertThat(daemon.linkNetworksOf(container(third))).as("step 2: the third app joins nothing").isEmpty();

            // 3. A read and a list of either app say the link both ways, and the mail app's Network tab says it too.
            String read = admin.call("read", Map.of("codes", List.of(mailCode, resolverCode))).text();
            assertThat(read).as("step 3: the read, both ways")
                .contains("reaches: " + resolverCode + " as " + name + " on 8080/tcp")
                .contains("reached by: " + mailCode + " on 8080/tcp");
            assertThat(admin.call("list", Map.of("kind", "app", "search", "resolver-" + tag)).text())
                .as("step 3: the list").contains("reached by").contains(mailCode);
            HttpResponse<String> tab = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, mail,
                HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken);
            assertThat(tab.body()).as("step 3: the Network tab's Connected to, through the one seam")
                .contains("data-hh-app-connected-line=\"app_link:").contains(name);

            // 3b. A list reads the links once per page, however many apps it lists and however many links they have.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceLinkModel.class)
                .getResolvedDatasource());
            probe.reset();
            admin.call("list", Map.of("kind", "app", "search", "resolver-" + tag));
            int oneAppOneLink = probe.queriesAgainst(InstanceLinkModel.MODEL_ID);
            McpHttpSession.Answer second = admin.call("app_link", Map.of("code", thirdCode, "reaches", resolverCode,
                "ports", "8080"));
            assertThat(second.error()).as("step 3b: " + second.text()).isFalse();
            probe.reset();
            String listed = admin.call("list", Map.of("kind", "app", "search", tag)).text();
            assertThat(listed).as("step 3b: more apps, the resolver reached by two").contains(mailCode)
                .contains(thirdCode).contains("reached by: " + mailCode + " on 8080/tcp; " + thirdCode);
            assertThat(probe.queriesAgainst(InstanceLinkModel.MODEL_ID))
                .as("step 3b: one read of the links for one app and one link as for more of both")
                .isEqualTo(oneAppOneLink).isEqualTo(1);
            assertThat(admin.call("app_link", Map.of("code", thirdCode, "reaches", resolverCode, "remove", true))
                .error()).as("step 3b: the second link removed").isFalse();

            // 3c. (R17 P9) An app that declares no port takes a link on any port, since what it listens on is not
            //     known; the answer names the sides not deployed yet, the verb agreeing with one or two of them.
            int quiet = app(cleanUp, "quiet-" + tag);
            int silent = app(cleanUp, "silent-" + tag);
            Map<String, Object> undeclared = FakeApps.settingsFor("v1");
            undeclared.remove("container_port");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(silent))
                .assign(InstanceModel.SETTINGS, undeclared).updateAll();
            String quietCode = McpCalls.code(InstanceModel.MODEL_ID, quiet, operator);
            String silentCode = McpCalls.code(InstanceModel.MODEL_ID, silent, operator);
            McpHttpSession.Answer bothWait = admin.call("app_link", Map.of("code", quietCode, "reaches", silentCode,
                "ports", "80/tcp"));
            assertThat(bothWait.error()).as("step 3c: " + bothWait.text()).isFalse();
            assertThat(bothWait.text()).as("step 3c: THE ASSERTION, accepted, both named, the verb plural")
                .contains("on 80/tcp").contains("takes effect when " + quietCode + ", " + silentCode + " are deployed");
            McpHttpSession.Answer oneWaits = admin.call("app_link", Map.of("code", mailCode, "reaches", silentCode,
                "ports", "80/tcp"));
            assertThat(oneWaits.text()).as("step 3c: THE ASSERTION, one side waiting, the verb singular")
                .contains("takes effect when " + silentCode + " is deployed");
            for (String from : List.of(quietCode, mailCode)) {
                assertThat(admin.call("app_link", Map.of("code", from, "reaches", silentCode, "remove", true))
                    .error()).as("step 3c: the link of " + from + " removed").isFalse();
            }

            // 4. A redeploy of either app keeps the reach: each new container joins before it starts, the resolver's
            //    under the same name; the resolver's command before its deploy runs in a one-shot that joins the link
            //    as its release does, under no name; the isolation sweep expects the network.
            Map<String, Object> migrating = FakeApps.settingsFor("v2");
            migrating.put("pre_deploy_command", "migrate --up");
            Row resolverRow = Models.get(InstanceModel.class).findById(resolver);
            resolverRow.set(InstanceModel.SETTINGS, migrating);
            Models.get(InstanceModel.class).save(resolverRow);
            McpCalls.deployed(admin, resolverCode, "step 4");
            String oneShot = container(resolver) + "-predeploy";
            assertThat(daemon.callsFor(oneShot)).as("step 4: the resolver's one-shot joined the link before it ran")
                .contains("link-connect:" + network + ":" + oneShot);
            assertThat(daemon.aliasesJoinedWith(network, oneShot)).as("step 4: under no name: its release answers to it")
                .isEmpty();
            FakeApps.setSettings(mail, "v2");
            McpCalls.deployed(admin, mailCode, "step 4");
            assertThat(daemon.linkMembersOf(network)).as("step 4: the new containers of both")
                .contains(container(mail), container(resolver));
            assertThat(daemon.aliasesOf(network, container(resolver))).as("step 4: the same name")
                .containsExactly(name);
            assertThat(WorkloadLinks.live()).as("step 4: the sweep's inventory holds the link")
                .anyMatch(link -> link.handle().equals(network));

            // 5. Removing the link closes the reach at once: the network goes with every member, and the reads say
            //    nothing of it any more; removing it twice is refused in words.
            McpHttpSession.Answer removed = admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "remove", true));
            assertThat(removed.error()).as("step 5: " + removed.text()).isFalse();
            assertThat(daemon.linkMembersOf(network)).as("step 5: closed at once").isEmpty();
            assertThat(admin.call("read", Map.of("codes", List.of(mailCode))).text()).as("step 5: unsaid")
                .doesNotContain("reaches:");
            assertRefused(admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode, "remove", true)),
                "step 5: twice", "has no link to that app");

            // 6. A project's person links two apps of his project, never one of another project he also works in.
            Row project = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "own-" + tag));
            Row other = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "other-" + tag));
            UUID person = ApiSupport.user(PREFIX + tag + "@hohenheim.local", "Link person");
            cleanUp.push(() -> Models.get(UserModel.class).delete(person));
            Projects.addMember(project, person);
            Projects.addMember(other, person);
            Projects.adoptRecord(project, InstanceModel.MODEL_ID, mail);
            Projects.adoptRecord(project, InstanceModel.MODEL_ID, resolver);
            Projects.adoptRecord(other, InstanceModel.MODEL_ID, third);
            McpHttpSession his = McpCalls.presetSession(server, endpoint, person, "Link person");
            assertRefused(his.call("app_link", Map.of("code", mailCode, "reaches", thirdCode, "ports", "8080")),
                "step 6: across projects", "only an administrator links apps across projects");
            McpHttpSession.Answer own = his.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "ports", "8080/tcp"));
            assertThat(own.error()).as("step 6: " + own.text()).isFalse();
            assertThat(daemon.linkMembersOf(network)).as("step 6: in effect again")
                .contains(container(mail), container(resolver));

            // 7. Someone holding an app outside any project is not offered a link of it.
            UUID loner = ApiSupport.user(PREFIX + "loner-" + tag + "@hohenheim.local", "Loner");
            cleanUp.push(() -> Models.get(UserModel.class).delete(loner));
            int solo = app(cleanUp, "solo-" + tag);
            RecordGrants.grant(GrantSubjectType.USER, loner, InstanceModel.MODEL_ID, solo,
                HohenheimCapabilities.MANAGE, true);
            String soloCode = McpCalls.code(InstanceModel.MODEL_ID, solo, operator);
            McpHttpSession lone = McpCalls.presetSession(server, endpoint, loner, "Loner");
            assertThat(lone.call("describe", Map.of("code", soloCode)).text()).as("step 7: not offered")
                .doesNotContain("app_link");
            assertThat(lone.call("app_link", Map.of("code", soloCode, "reaches", resolverCode, "ports", "8080"))
                .error()).as("step 7: refused").isTrue();

            // 7b. A join to a master gives the resolver another code, twice: the running container answers to the name
            //     it joined with, and made anew to all three, which every read names. Another app that has its first
            //     code by now takes that name only from an app linked to both.
            long highest = Long.parseLong(thirdCode.substring(InstanceModel.CODE.prefix().length())) + 500;
            InstanceModel apps7b = Models.get(InstanceModel.class);
            InstanceModel.CODE.adopt(apps7b, String.valueOf(resolver), InstanceModel.CODE.prefix() + highest);
            String newest = InstanceModel.CODE.prefix() + (highest + 1);
            InstanceModel.CODE.adopt(apps7b, String.valueOf(resolver), newest);
            List<String> every = List.of("ap" + (highest + 1) + ".internal", "ap" + highest + ".internal", name);
            assertThat(daemon.aliasesOf(network, container(resolver))).as("step 7b: running, as it joined")
                .containsExactly(name);
            assertThat(admin.call("read", Map.of("codes", List.of(mailCode))).text()).as("step 7b: the read names all")
                .contains(newest + " as " + String.join(" or ", every) + " on 8080/tcp");
            FakeApps.setSettings(resolver, "v3");
            McpCalls.deployed(admin, newest, "step 7b");
            assertThat(daemon.aliasesOf(network, container(resolver))).as("step 7b: made anew, every name")
                .containsExactlyElementsOf(every);
            InstanceModel.CODE.adopt(apps7b, String.valueOf(third), resolverCode);
            McpHttpSession.Answer both = admin.call("app_link", Map.of("code", mailCode, "reaches", resolverCode,
                "ports", "8080"));
            assertThat(both.text()).as("step 7b: the code is the third app's now").contains("reached as " + name);
            FakeApps.setSettings(resolver, "v4");
            McpCalls.deployed(admin, newest, "step 7b");
            assertThat(daemon.aliasesOf(network, container(resolver))).as("step 7b: the name is the third app's there")
                .containsExactlyElementsOf(every.subList(0, 2));
            assertThat(daemon.aliasesOf(AppLinks.linkHandle(mail, third), container(third))).as("step 7b: the third app")
                .contains(name);

            // 8. Removing the reached app removes its links and their network.
            new InstanceService().destroy(resolver);
            assertThat(Models.get(InstanceLinkModel.class).findTouching(List.of(resolver)))
                .as("step 8: its links are gone").isEmpty();
            assertThat(daemon.linkMembersOf(network)).as("step 8: and their network").isEmpty();
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }

    /** @return an app of the fake image, its links and the app removed at the end */
    private static int app(Deque<Runnable> cleanUp, String name) {
        int id = FakeApps.application(PREFIX + name, "v1");
        cleanUp.push(() -> {
            Models.get(InstanceLinkModel.class).find().where(InstanceLinkModel.INSTANCE_ID.eq(id))
                .or(InstanceLinkModel.TARGET_INSTANCE_ID.eq(id)).all()
                .forEach(link -> Models.get(InstanceLinkModel.class).delete(link));
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    /** @return the container serving an app now */
    private static String container(int appId) {
        return FakeDockerDaemon.handleOf(Objects.requireNonNull(ApplicationReleases.consumerInstanceOf(appId),
            "the app serves"));
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }
}
