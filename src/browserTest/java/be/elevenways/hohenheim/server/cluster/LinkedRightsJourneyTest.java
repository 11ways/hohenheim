package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.ManagePanel;
import be.elevenways.hohenheim.server.cms.ProjectAddressParts;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.browser.PlaywrightEngine;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.AuthEndpoints;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.AuthModels;
import be.elevenways.zenit.auth.server.RecordGrantOrphans;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.cms.PersonReachPage;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.peer.MasterWord;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.HeldRights;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.Proxy;
import java.net.Socket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.fork;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.telling;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.toldApp;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two people who are no administrator, and the things of two linked servers (FO295): Ann holds the console and the
 * power of one app of Kuifje, Ben is Manager of a project that holds an app of Merlina. Each finds and does exactly
 * that, the server the app stands on judging every call again from the master's word, and both lose it with the grant,
 * the project or the link.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedRightsJourneyTest {

    private static final String MASTER_HOST = "robbedoes.rights.test";
    /** The project's own address. */
    private static final String DOOR = "project.rights.test";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    private final Deque<AutoCloseable> opened = new ArrayDeque<>();

    /** An app of a linked server: its key there and its code. */
    private record App(String key, String code) {
        static App of(String answer) {
            String[] words = after("app ", answer).split(" ");
            return new App(words[0], words[1]);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        while (!this.opened.isEmpty()) {
            this.opened.pop().close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
        HardDeletes.where(Models.get(SiteDomainModel.class), SiteDomainModel.HOSTNAME.eq(DOOR));
    }

    @Test
    void twoPeopleReachWhatTheyWereGivenOnTwoLinkedServers() throws Exception {
        ForkedHohenheim kuifje = fork(directory, "Kuifje", "kuifje.rights.test", MASTER_HOST, APP.port(), this.opened);
        ForkedHohenheim merlina = fork(directory, "Merlina", "merlina.rights.test", MASTER_HOST, APP.port(),
            this.opened);
        link("Kuifje", "kuifje.rights.test", kuifje);
        link("Merlina", "merlina.rights.test", merlina);
        App anns = App.of(kuifje.ask("fake-app anns-app"));
        App hidden = App.of(kuifje.ask("fake-app hidden-app"));
        App bens = App.of(merlina.ask("fake-app bens-app"));
        settle(kuifje);
        settle(merlina);
        String kuifjePeer = ClusterRecords.peerKey(server("Kuifje"));
        String merlinaPeer = ClusterRecords.peerKey(server("Merlina"));
        UUID ann = ApiSupport.user("ann@rights.test", "Ann Rights");
        UUID ben = ApiSupport.user("ben@rights.test", "Ben Rights");
        McpHttpSession admin = assistant(TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

        // 1. The operator gives: two rights on one app to Ann, a project with an app to Ben. All of it is kept here.
        String annCode = RecordCodes.codeUnjudged(UserModel.MODEL_ID, ann.toString());
        for (String access : List.of(HohenheimCapabilities.CONSOLE, HohenheimCapabilities.POWER)) {
            ok(admin.call("share_set", Map.of("record", anns.code(), "to", annCode, "access", access)));
        }
        ok(admin.call("project_set", Map.of("name", "Rights project")));
        Row project = Objects.requireNonNull(Models.get(ProjectModel.class).find()
            .where(ProjectModel.NAME.eq("Rights project")).first());
        String projectCode = RecordCodes.codeUnjudged(ProjectModel.MODEL_ID,
            String.valueOf((Object) project.get(ProjectModel.ID)));
        ok(admin.call("share_set", Map.of("record", bens.code(), "to", projectCode, "access",
            HohenheimCapabilities.MANAGE)));
        ok(admin.call("project_person_set", Map.of("project", projectCode, "email", "ben@rights.test", "role",
            "manager")));
        assertThat(RecordGrants.listForRecord(InstanceModel.MODEL_ID, held(kuifjePeer, anns)))
            .as("step 1: Ann's two rights, on the master").hasSize(2);
        assertThat(kuifje.ask("started " + anns.key())).as("step 1: it runs").startsWith("started running");

        // 2. Each lists their own app alone; every other code of a linked server answers as a code nobody gave.
        McpHttpSession annsOwn = assistant(ann, "Ann Rights");
        McpHttpSession bensOwn = assistant(ben, "Ben Rights");
        assertThat(annsOwn.call("list", Map.of("kind", "app")).text()).as("step 2: Ann's list")
            .contains(anns.code() + " anns-app").doesNotContain("hidden-app").doesNotContain("bens-app");
        assertThat(bensOwn.call("list", Map.of("kind", "app")).text()).as("step 2: Ben's list")
            .contains(bens.code() + " bens-app").doesNotContain("anns-app").doesNotContain("hidden-app");
        for (String other : List.of(hidden.code(), bens.code())) {
            asUnknown(annsOwn, "read", Map.of("codes", List.of(other)), other);
            asUnknown(annsOwn, "power", Map.of("code", other, "action", "restart"), other);
        }
        asUnknown(bensOwn, "power", Map.of("code", anns.code(), "action", "restart"), anns.code());

        // 3. Ann restarts hers, and Kuifje runs it; what she was not given is refused, here and there.
        String before = kuifje.ask("started " + anns.key());
        ok(annsOwn.call("power", Map.of("code", anns.code(), "action", "restart")));
        settle(kuifje);
        assertThat(kuifje.ask("started " + anns.key())).as("step 3: restarted there").isNotEqualTo(before)
            .startsWith("started running");
        refused(annsOwn.call("app_exec", Map.of("code", anns.code(), "command", "id")));
        refused(annsOwn.call("variable_set", Map.of("owner", anns.code(), "set",
            List.of(Map.of("key", "PLANTED", "value", "x")))));
        refused(annsOwn.call("delete", Map.of("code", anns.code())));
        assertThat(kuifje.ask("variables " + anns.key())).as("step 3: nothing was set").doesNotContain("PLANTED");

        // 4. Ben manages his: a variable of it lands on Merlina. Commands are no part of a Manager's role.
        ok(bensOwn.call("variable_set", Map.of("owner", bens.code(), "set",
            List.of(Map.of("key", "GREETING", "value", "bens")))));
        assertThat(merlina.ask("variables " + bens.key())).as("step 4: set there").contains("GREETING=bens");
        refused(bensOwn.call("app_exec", Map.of("code", bens.code(), "command", "id")));
        ok(admin.call("project_person_set", Map.of("project", projectCode, "email", "ben@rights.test", "commands",
            true)));
        assertThat(HeldRights.given(Set.of(kuifjePeer, merlinaPeer), context(ben, "Ben Rights")).get(merlinaPeer)
            .get(InstanceModel.MODEL_ID).get(bens.key())).as("step 4: beside his role once it is given")
            .contains(HohenheimCapabilities.EXEC);

        // 5. The pages: "Your services" lists the app with its server, and opens it; nobody opens another's.
        assertThat(page(ann, "/manage/apps").body()).as("step 5: Ann's apps").contains("anns-app").contains("Kuifje")
            .doesNotContain("hidden-app").doesNotContain("Merlina");
        assertThat(page(ann, "/manage/apps").body().replaceAll("(?s)<(script|style|template).*?</\\1>|<[^>]*>", " ")
            .replaceAll("\\s+", " ")).as("step 5: and Apps stands in her menu").contains("Overview Apps");
        String instances = "/manage/instances/";
        assertThat(page(ann, instances + kuifjePeer + "-" + anns.key() + "/page/overview").statusCode())
            .as("step 5: her app's page").isEqualTo(200);
        assertThat(page(ann, instances + kuifjePeer + "-" + hidden.key() + "/page/overview").statusCode())
            .as("step 5: not another's").isEqualTo(404);
        assertThat(page(ann, "/admin/apps").statusCode()).as("step 5: no administrator's panel").isEqualTo(403);
        // Their first page names it too, and says how its files and commands are reached without an account there.
        assertThat(page(ann, "/manage/dashboard").body()).as("step 5: THE ASSERTION -- on Ann's first page")
            .contains(kuifjePeer + "-" + anns.key()).contains("anns-app").doesNotContain("hidden-app");
        String bensPage = page(ben, instances + merlinaPeer + "-" + bens.key() + "/page/overview").body();
        assertThat(bensPage).as("step 5: who runs commands in it").contains("Files and commands on Merlina")
            .contains("An assistant runs commands in it, by the code " + bens.code());
        assertThat(page(ann, instances + kuifjePeer + "-" + anns.key() + "/page/overview").body())
            .as("step 5: not who holds no such right").doesNotContain("Files and commands on");

        // 5a. Once Kuifje lets this server only look, nothing of its apps nor of the machine itself is offered there.
        Row kuifjeLink = server("Kuifje");
        String itsApp = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, kuifjePeer + "-" + anns.key(),
            "overview").toUrl();
        String itsMachine = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, PeerRecords.rowsOf(kuifjePeer,
            Models.get(HostModel.class)).getFirst().listKey(), HohenheimSlugs.Tab.SYSTEM).toUrl();
        Map<String, String> offers = Map.of(itsApp, "snapshot_instance", itsMachine, "restart_server");
        offers.forEach((path, press) -> assertThat(page(null, path).body()).as("step 5a: before, %s", path)
            .contains(press));
        MasterReach.heard(kuifjeLink, Map.of(MasterReach.KEY, true));
        try {
            offers.forEach((path, press) -> assertThat(page(null, path).body())
                .as("step 5a: THE ASSERTION -- none that is refused, %s", path).doesNotContain(press));
            // Nor its move, whose every press would be refused, nor to somebody without an account there the ways in.
            assertThat(page(null, moveOf(itsApp)).statusCode()).as("step 5a: no Move tab").isEqualTo(404);
            MasterReach.heard(server("Merlina"), Map.of(MasterReach.KEY, true));
            assertThat(page(ben, instances + merlinaPeer + "-" + bens.key() + "/page/overview").body())
                .as("step 5a: THE ASSERTION -- no way into Ben's app").doesNotContain("Files and commands on Merlina");
        } finally {
            MasterReach.heard(kuifjeLink, Map.of());
            MasterReach.heard(server("Merlina"), Map.of());
        }
        assertThat(page(null, moveOf(itsApp)).statusCode()).as("step 5a: its Move tab is back").isEqualTo(200);

        // 5b. At the project's own address its apps stand in groups, Merlina's among them, saying where it is.
        OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD, ZenitPlacementSurface.HTTP_API)
            .caller(TenantConduits.operator()).subjects(List.of(project)).form(Map.of("hostname", DOOR))).value();
        String home = atDoor(ben, "/manage/apps");
        assertThat(home).as("step 5b: drawn in groups").contains("data-cms-grouped-list");
        assertThat(home.substring(home.indexOf("data-cms-grouped-list"))).as("step 5b: THE ASSERTION -- with his app")
            .contains("bens-app").contains("Merlina").contains(merlinaPeer + "-" + bens.key());

        // 6. The operator reads who may do what on the app's own Access tab, and on each person's page.
        HttpResponse<String> access = page(null, CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
            kuifjePeer + "-" + anns.key(), AuthEndpoints.RECORD_ACCESS_SLUG).toUrl());
        assertThat(access.statusCode()).as("step 6: the Access tab of a linked app").isEqualTo(200);
        assertThat(access.body()).as("step 6: names Ann").contains("Ann Rights");
        assertThat(reach(ann)).as("step 6: Ann's page").contains("anns-app").contains("App on Kuifje, shared directly")
            .contains("Console and power")
            .contains(kuifjePeer + "-" + anns.key());
        assertThat(reach(ben)).as("step 6: Ben's page").contains("Rights project").contains("bens-app, on Merlina")
            .contains("Manager, runs commands").doesNotContain("Snapshots, shell");

        // 6b. Who gave what stands in the log under the app's own name, for an administrator alone.
        String log = page(null, "/admin/activity").body();
        assertThat(log).as("step 6b: the operator reads it").contains("anns-app").doesNotContain(HeldRow.SUBJECT_PREFIX);
        assertThat(History.admits(context(ann, "Ann Rights"), InstanceModel.MODEL_ID, held(kuifjePeer, anns)))
            .as("step 6b: Ann reads no log of it").isFalse();

        this.screens(ann, ben, Map.of("access-tab", CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                kuifjePeer + "-" + anns.key(), AuthEndpoints.RECORD_ACCESS_SLUG).toUrl(),
            "person-ann", reachPath(ann), "person-ben", reachPath(ben), "project-people",
            "/admin/projects/" + project.get(ProjectModel.ID) + "/page/members", "log", "/admin/activity"));

        // 7. The nightly sweep of grants on things that are gone leaves these alone: the apps live elsewhere.
        RecordGrantOrphans.purge(AuthModels.datasource());
        assertThat(RecordGrants.listForRecord(InstanceModel.MODEL_ID, held(kuifjePeer, anns)))
            .as("step 7: Ann's rights stand").hasSize(2);
        assertThat(RecordGrants.listForRecord(InstanceModel.MODEL_ID, held(merlinaPeer, bens)))
            .as("step 7: the project's too").hasSize(1);

        // 8. A right taken away is gone at the next call.
        RecordGrants.revoke(GrantSubjectType.USER, ann, InstanceModel.MODEL_ID, held(kuifjePeer, anns),
            HohenheimCapabilities.POWER);
        refused(annsOwn.call("power", Map.of("code", anns.code(), "action", "restart")));
        ok(annsOwn.call("read", Map.of("codes", List.of(anns.code()))));

        // 9. The link with Kuifje ends: every right on its things with it, and nothing of Merlina's.
        LinkedServers.remove(server("Kuifje"));
        assertThat(Models.get(RecordGrantModel.class).find().noCache()
            .where(RecordGrantModel.RECORD_ID.startsWith(HeldRow.SUBJECT_PREFIX + kuifjePeer)).count())
            .as("step 9: none is left").isZero();
        asUnknown(annsOwn, "read", Map.of("codes", List.of(anns.code())), anns.code());
        ok(bensOwn.call("read", Map.of("codes", List.of(bens.code()))));
    }

    @Test
    void whatIsGivenOnALinkedServersThingsReachesNothingBesideThem() throws Exception {
        // 1. A server kept to the first administrator, and an open one, each with an app; Ann holds the first's. An app
        //    of this server has the same number.
        AccessContext first = AccessContext.detached(new UserPrincipal(TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin"));
        UUID second = ApiSupport.user("second-rights@hohenheim.local", "Second administrator");
        TenantConduits.grantOperator(second);
        UUID ann = ApiSupport.user("ann-here@rights.test", "Ann Here");
        String namesake = String.valueOf(ApiSupport.instance("own-namesake"));
        UUID id = ClusterJourneys.plant("Hohenheim 7", "https://seven.rights.test");
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
        ServerSight.keepNew(id, first);
        String open = ClusterJourneys.plant("Kuifje", "https://kuifje.rights.test").toString();
        PeerRecords.sync(id.toString(), telling(1, toldApp(namesake, "AP8001")));
        PeerRecords.sync(open, telling(1, toldApp("5", "AP8002")));
        String subject = HeldRow.of(id.toString(), namesake).subjectKey();
        RecordGrants.grant(GrantSubjectType.USER, ann, InstanceModel.MODEL_ID, subject, HohenheimCapabilities.CONSOLE,
            true);

        // 2. Ann's page names that app and its server to who is shown the server, never this server's namesake; the
        //    other administrator reads nothing of either.
        assertThat(reach(ann)).as("step 2: its person").contains("app AP8001").contains("App on Hohenheim 7, shared")
            .contains("Console").doesNotContain("own-namesake");
        HttpResponse<String> unnamed = page(second, reachPath(ann));
        assertThat(unnamed.statusCode()).as("step 2: another administrator").isEqualTo(200);
        assertThat(unnamed.body()).as("step 2: is told nothing of it").contains("Ann Here").doesNotContain("AP8001")
            .doesNotContain("Hohenheim 7");

        // 3. Work done for nobody reaches no linked server's things; the system's own reaches the open one's.
        AtomicReference<List<Row>> nobody = new AtomicReference<>();
        Thread bare = Thread.ofPlatform().start(() -> nobody.set(ServerSight.reached()));
        bare.join();
        assertThat(nobody.get()).as("step 3: for nobody").isEmpty();
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.MOVED_GRANTS, () -> assertThat(ServerSight.reached())
            .as("step 3: the system's own").extracting(row -> row.get(LinkedServerModel.NAME)).containsExactly("Kuifje"));

        // 4. Asking what a person is given costs one read for who is given nothing there, and as many for one app as
        //    for many.
        assertThat(readsOfGiven(id, second)).as("step 4: nothing given").isLessThanOrEqualTo(readsOfGiven(id, ann));
        int one = readsOfGiven(id, ann);
        SharedRow[] many = new SharedRow[12];
        for (int at = 0; at < many.length; at++) {
            many[at] = toldApp(String.valueOf(100 + at), "AP81" + (10 + at));
        }
        PeerRecords.sync(id.toString(), telling(2, many));
        for (SharedRow app : many) {
            RecordGrants.grant(GrantSubjectType.USER, ann, InstanceModel.MODEL_ID,
                HeldRow.of(id.toString(), app.key()).subjectKey(), HohenheimCapabilities.CONSOLE, true);
        }
        assertThat(readsOfGiven(id, ann)).as("step 4: flat").isEqualTo(one);

        // 5. On the linked server's side: a person its master speaks for is given what the master names, and nothing of
        //    what is shared with every account there, which an account does reach.
        Row list = Models.get(AccessListModel.class).createEmptyRow();
        list.set(AccessListModel.NAME, "Shared with everyone");
        list.set(AccessListModel.SHARED, true);
        Models.get(AccessListModel.class).save(list);
        Row master = Objects.requireNonNull(LinkedServers.byId(UUID.fromString(open)));
        master.set(LinkedServerModel.ROLE, LinkRole.MANAGED_BY.token());
        MasterWord word = new MasterWord(Set.of(ManagePanel.ACCESS.value()), Map.of(InstanceModel.MODEL_ID,
            Set.of(HohenheimCapabilities.MANAGE, HohenheimCapabilities.VIEW)), List.of())
            .ofRecords(Set.of(ManagePanel.ACCESS.value()), Map.of(InstanceModel.MODEL_ID, Map.of(namesake,
                Set.of(HohenheimCapabilities.MANAGE, HohenheimCapabilities.VIEW))));
        AccessContext spoken = AccessContext.detached(ClusterHandlers.spokenFor(master, ann, "Ann Here", word));
        AccessContext account = AccessContext.detached(new UserPrincipal(ann, "Ann Here"));
        Object listId = list.get(AccessListModel.ID);
        assertThat(HohenheimAccess.canUseAccessList(account, listId)).as("step 5: an account").isTrue();
        assertThat(HohenheimAccess.canUseAccessList(spoken, listId)).as("step 5: THE ASSERTION -- not theirs").isFalse();
        assertThat(Models.get(AccessListModel.class).find().where(HohenheimAccess.accessListScope(spoken)).count())
            .as("step 5: nor listed").isZero();
        assertThat(spoken.hasCapability(InstanceModel.MODEL_ID, namesake, HohenheimCapabilities.MANAGE))
            .as("step 5: the app the master names is").isTrue();
        Models.get(AccessListModel.class).delete(list);
    }

    /** @return how many statements it takes to ask what this master's grants give the person on that server */
    private static int readsOfGiven(UUID server, UUID person) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(RecordGrantModel.class)
            .getResolvedDatasource());
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(() -> HeldRights.given(Set.of(server.toString()), context(person, "Asked")))
                .executed().size();
        }
    }

    private static String held(String peer, App app) {
        return HeldRow.of(peer, app.key()).subjectKey();
    }

    private static Row server(String name) {
        return Objects.requireNonNull(Models.get(LinkedServerModel.class).find().noCache()
            .where(LinkedServerModel.NAME.eq(name)).first());
    }

    private static AccessContext context(UUID person, String name) {
        return AccessContext.detached(new UserPrincipal(person, name));
    }

    private static String reach(UUID person) {
        HttpResponse<String> page = page(null, reachPath(person));
        assertThat(page.statusCode()).as("the person's page").isEqualTo(200);
        return page.body();
    }

    private static String reachPath(UUID person) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, "users", person, PersonReachPage.SLUG).toUrl();
    }

    /** @return what the person is answered at the project's own address, asked by that name */
    private static String atDoor(UUID person, String path) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", APP.port())) {
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + DOOR + "\r\nCookie: "
                + SessionCookies.requestHeaderValue(ClusterJourneys.sessionOf(person))
                + "\r\nAccept: text/html\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * The pages as drawn, in both languages at a desk's and a phone's width, into {@code build/screens/}: only when the
     * run declares {@code hohenheim.screens}, for a look beside the board.
     */
    private void screens(UUID ann, UUID ben, Map<String, String> operators) {
        if (System.getProperty("hohenheim.screens") == null) {
            return;
        }
        try (Playwright playwright = Playwright.create(); Browser browser = PlaywrightEngine.declared()
                .launch(playwright)) {
            for (String language : List.of("en", "nl")) {
                for (int width : new int[] {1440, 390}) {
                    Map<String, String> theirs = Map.of("services", "/manage/apps");
                    shots(browser, language, width, ann, "ann", theirs);
                    shots(browser, language, width, ben, "ben", theirs);
                    shots(browser, language, width, ben, "ben-at-address", theirs);
                    shots(browser, language, width, TenantConduits.operatorUser().get(UserModel.ID), "operator",
                        operators);
                }
            }
        }
    }

    private static void shots(Browser browser, String language, int width, UUID person, String who,
                              Map<String, String> pages) {
        String[] cookie = SessionCookies.requestHeaderValue(ClusterJourneys.sessionOf(person)).split("=", 2);
        // The project's own address is reached by its name, the server standing in as the browser's proxy.
        boolean atDoor = who.endsWith("-at-address");
        Browser.NewContextOptions options = new Browser.NewContextOptions().setLocale(language)
            .setViewportSize(width, 900);
        if (atDoor) {
            options.setProxy(new Proxy("http://127.0.0.1:" + APP.port()));
        }
        String origin = atDoor ? "http://" + DOOR : "http://127.0.0.1:" + APP.port();
        try (BrowserContext context = browser.newContext(options)) {
            context.addCookies(List.of(new Cookie(cookie[0], cookie[1]).setDomain(atDoor ? DOOR : "127.0.0.1")
                .setPath("/")));
            Page shown = context.newPage();
            pages.forEach((name, path) -> {
                shown.navigate(origin + path);
                shown.waitForLoadState(LoadState.NETWORKIDLE);
                shown.screenshot(new Page.ScreenshotOptions().setFullPage(true).setPath(Path.of("build", "screens",
                    "rights-" + who + "-" + name + "-" + language + "-" + width + ".png")));
            });
        }
    }

    /** @return the page as the browser of the person, null for the operator, is answered it */
    private static HttpResponse<String> page(UUID person, String path) {
        return person == null ? ClusterJourneys.asAdministrator(APP.port(), path)
            : ClusterJourneys.as(person, APP.port(), path);
    }

    private static McpHttpSession assistant(UUID person, String name) {
        return McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            McpHttpSession.endpoint(APP.port(), HohenheimMcpModule.SERVER_NAME), person, name);
    }

    private static void ok(McpHttpSession.Answer answer) {
        assertThat(answer.error()).as(answer.text()).isFalse();
    }

    private static void refused(McpHttpSession.Answer answer) {
        assertThat(answer.error()).as("refused: " + answer.text()).isTrue();
    }

    /** The answer to a code of a thing the person may not know of is the one to a code nobody gave. */
    private static void asUnknown(McpHttpSession session, String tool, Map<String, Object> arguments, String code)
            throws Exception {
        String unknown = "AP987654";
        Map<String, Object> other = new LinkedHashMap<>(arguments);
        other.replaceAll((key, value) -> value.equals(code) ? unknown : value instanceof List<?> ? List.of(unknown)
            : value);
        assertThat(session.call(tool, arguments).text().replace(code, unknown)).as("%s of %s, as unknown", tool, code)
            .isEqualTo(session.call(tool, other).text());
    }

    /** @return the Move tab beside an app's overview */
    private static String moveOf(String overview) {
        return overview.replace("/overview", "/" + HohenheimSlugs.Tab.MIGRATE);
    }
}
